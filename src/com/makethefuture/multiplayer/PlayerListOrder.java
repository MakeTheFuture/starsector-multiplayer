package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Shared, viewer-independent ordering for the Players HUD and the In-Session Players list.
 *
 * <p>Display order groups every attached player directly under the fleet owner they belong to:
 * <pre>
 * Host
 *   Host's Ride-Along players (A-Z), then Host's Spectators (A-Z)
 * each Own-Fleet owner (A-Z)
 *   that owner's Ride-Along players (A-Z), then that owner's Spectators (A-Z)
 * unattached Ride-Along / Spectator players (A-Z, no branch connector)
 * </pre>
 */
public final class PlayerListOrder {
    private PlayerListOrder() {}

    /** Declaration order is the role rank; display order is produced by {@link #arrange}. */
    public enum Role {
        HOST,
        OWN_FLEET,
        RIDE_ALONG,
        SPECTATOR
    }

    /** Tree connector drawn beside a child row. */
    public enum Branch {
        /** Not a child row (fleet owner), or an unattached rider/spectator: no connector. */
        NONE,
        /** More children of the same fleet owner follow below. */
        MID,
        /** Last child of this fleet owner. */
        END
    }

    /** Explicit "no target fleet" parent value (e.g. a free-cam Spectator). */
    public static final String NO_TARGET = "-";

    public interface KeyExtractor<T> {
        Key key(T item);
    }

    public static final class Key {
        public final Role role;
        public final String name;
        public final String peerId;
        /**
         * Peer id of the fleet owner this Ride-Along rides in / this Spectator watches.
         * Empty defaults to the session Host for Ride-Along and Spectator players.
         * {@link #NO_TARGET} means explicitly unattached.
         */
        public final String parentPeerId;

        public Key(Role role, String name, String peerId) {
            this(role, name, peerId, null);
        }

        public Key(Role role, String name, String peerId, String parentPeerId) {
            this.role = role == null ? Role.OWN_FLEET : role;
            this.name = (name == null || name.trim().isEmpty()) ? "Player" : name.trim();
            this.peerId = peerId == null ? "" : peerId;
            String p = parentPeerId == null ? "" : parentPeerId.trim();
            if (p.isEmpty() && (this.role == Role.RIDE_ALONG || this.role == Role.SPECTATOR)) {
                p = MultiplayerSession.HOST_PEER_ID;
            }
            this.parentPeerId = p;
        }

        boolean child() {
            return role == Role.RIDE_ALONG || role == Role.SPECTATOR;
        }
    }

    /** One output row: the item, its branch connector, and the fleet owner it is attached to ("" if none). */
    public static final class Placed<T> {
        public final T item;
        public final Branch branch;
        public final String attachedTo;

        Placed(T item, Branch branch, String attachedTo) {
            this.item = item;
            this.branch = branch;
            this.attachedTo = attachedTo == null ? "" : attachedTo;
        }

        public boolean attached() { return branch != Branch.NONE; }
    }

    /** The room host always ranks first; spectators rank last even if a stale rider assignment remains. */
    public static Role classify(boolean host, String peerId, boolean spectator, String riderOf) {
        if (host || MultiplayerSession.HOST_PEER_ID.equals(peerId)) return Role.HOST;
        if (spectator) return Role.SPECTATOR;
        if (com.makethefuture.multiplayer.net.RiderProtocol.isRiderPeer(riderOf)) return Role.RIDE_ALONG;
        return Role.OWN_FLEET;
    }

    public static Role localRole(MultiplayerSession session) {
        if (session == null) return Role.OWN_FLEET;
        if (session.isHostSide()) return Role.HOST;
        boolean spectator = session.isLocalSpectator();
        String riderOf = "";
        if (!spectator) {
            RiderFleetController riders = RiderFleetController.get();
            if (riders != null) riderOf = riders.getLocalRiderOf();
        }
        return classify(false, session.getMyPeerId(), spectator, riderOf);
    }

    public static Role remoteRole(MultiplayerSession.RemotePeer peer) {
        if (peer == null) return Role.OWN_FLEET;
        return classify(false, peer.id, peer.spectator, peer.riderOf);
    }

    /** Fleet owner a local player is attached to: riders report their fleet owner; Spectators watch the Host today. */
    public static String localParent(MultiplayerSession session) {
        if (session == null || session.isHostSide() || session.isLocalSpectator()) return "";
        RiderFleetController riders = RiderFleetController.get();
        return riders == null ? "" : riders.getLocalRiderOf();
    }

    /** Fleet owner a remote player is attached to ("" = default Host for riders/spectators). */
    public static String remoteParent(MultiplayerSession.RemotePeer peer) {
        if (peer == null || peer.spectator) return "";
        return peer.riderOf == null ? "" : peer.riderOf;
    }

    static int nameCompare(Key a, Key b) {
        int c = a.name.toLowerCase(Locale.ROOT).compareTo(b.name.toLowerCase(Locale.ROOT));
        if (c != 0) return c;
        return a.peerId.compareTo(b.peerId);
    }

    public static final Comparator<Key> COMPARATOR = new Comparator<Key>() {
        @Override public int compare(Key a, Key b) {
            if (a == b) return 0;
            if (a == null) return 1;
            if (b == null) return -1;
            int c = Integer.compare(a.role.ordinal(), b.role.ordinal());
            if (c != 0) return c;
            return nameCompare(a, b);
        }
    };

    static final Comparator<Key> NAME_ORDER = new Comparator<Key>() {
        @Override public int compare(Key a, Key b) { return nameCompare(a, b); }
    };

    public static <T> Comparator<T> comparator(final KeyExtractor<T> extractor) {
        return new Comparator<T>() {
            @Override public int compare(T a, T b) {
                if (a == b) return 0;
                if (a == null) return 1;
                if (b == null) return -1;
                return COMPARATOR.compare(extractor.key(a), extractor.key(b));
            }
        };
    }

    /**
     * Groups players under their fleet owners and assigns branch connectors.
     * Null items are kept at the end with no connector. The input is never modified.
     */
    public static <T> List<Placed<T>> arrange(List<T> items, KeyExtractor<T> extractor) {
        List<Placed<T>> out = new ArrayList<Placed<T>>();
        if (items == null) return out;
        List<T> nulls = new ArrayList<T>();
        List<T> present = new ArrayList<T>();
        Map<T, Key> keys = new IdentityHashMap<T, Key>();
        for (T it : items) {
            if (it == null) { nulls.add(it); continue; }
            Key k = extractor.key(it);
            if (k == null) k = new Key(Role.OWN_FLEET, null, null);
            keys.put(it, k);
            present.add(it);
        }

        // Fleet owners by peer id. A Host row with an empty id still answers to "host".
        Map<String, T> owners = new HashMap<String, T>();
        List<T> hosts = new ArrayList<T>();
        List<T> ownFleets = new ArrayList<T>();
        for (T it : present) {
            Key k = keys.get(it);
            if (k.role == Role.HOST) {
                hosts.add(it);
                String id = k.peerId.isEmpty() ? MultiplayerSession.HOST_PEER_ID : k.peerId;
                if (!owners.containsKey(id)) owners.put(id, it);
                if (!owners.containsKey(MultiplayerSession.HOST_PEER_ID)) owners.put(MultiplayerSession.HOST_PEER_ID, it);
            } else if (k.role == Role.OWN_FLEET) {
                ownFleets.add(it);
                if (!k.peerId.isEmpty() && !owners.containsKey(k.peerId)) owners.put(k.peerId, it);
            }
        }
        final Map<T, Key> kk = keys;
        Comparator<T> byName = new Comparator<T>() {
            @Override public int compare(T a, T b) { return nameCompare(kk.get(a), kk.get(b)); }
        };
        Collections.sort(hosts, byName);
        Collections.sort(ownFleets, byName);

        Map<T, List<T>> riders = new IdentityHashMap<T, List<T>>();
        Map<T, List<T>> spectators = new IdentityHashMap<T, List<T>>();
        List<T> unattached = new ArrayList<T>();
        Set<T> placedOwners = Collections.newSetFromMap(new IdentityHashMap<T, Boolean>());
        for (T it : present) {
            Key k = keys.get(it);
            if (!k.child()) continue;
            T owner = NO_TARGET.equals(k.parentPeerId) ? null : owners.get(k.parentPeerId);
            if (owner == null || owner == it) { unattached.add(it); continue; }
            Map<T, List<T>> bucket = k.role == Role.RIDE_ALONG ? riders : spectators;
            List<T> list = bucket.get(owner);
            if (list == null) { list = new ArrayList<T>(); bucket.put(owner, list); }
            list.add(it);
        }

        List<T> topLevel = new ArrayList<T>(hosts);
        topLevel.addAll(ownFleets);
        for (T owner : topLevel) {
            if (!placedOwners.add(owner)) continue;
            out.add(new Placed<T>(owner, Branch.NONE, ""));
            List<T> kids = new ArrayList<T>();
            List<T> r = riders.get(owner);
            if (r != null) { Collections.sort(r, byName); kids.addAll(r); }
            List<T> s = spectators.get(owner);
            if (s != null) { Collections.sort(s, byName); kids.addAll(s); }
            String ownerId = keys.get(owner).peerId;
            for (int i = 0; i < kids.size(); i++) {
                out.add(new Placed<T>(kids.get(i), i == kids.size() - 1 ? Branch.END : Branch.MID, ownerId));
            }
        }
        // Extra Host rows that were not indexed as owners (duplicate "host" ids) still appear.
        Collections.sort(unattached, byName);
        for (T it : unattached) out.add(new Placed<T>(it, Branch.NONE, ""));
        for (T n : nulls) out.add(new Placed<T>(n, Branch.NONE, ""));
        return out;
    }

    /** Returns a new list in grouped display order; the input is never modified. */
    public static <T> List<T> sorted(List<T> items, KeyExtractor<T> extractor) {
        List<T> out = new ArrayList<T>();
        for (Placed<T> p : arrange(items, extractor)) out.add(p.item);
        return out;
    }
}
