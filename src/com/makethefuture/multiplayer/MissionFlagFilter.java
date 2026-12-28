package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.SectorEntityToken;
import com.fs.starfarer.api.campaign.comm.IntelInfoPlugin;
import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.SharedMissionProtocol;
import com.makethefuture.multiplayer.net.SharedMissionProtocol.MissionScope;
import com.makethefuture.multiplayer.net.SpaceEntitiesProtocol;
import com.makethefuture.multiplayer.net.WireCodec;
import com.makethefuture.multiplayer.net.WorldProgressProtocol;
import com.makethefuture.multiplayer.net.WorldStateProtocol;

/** Shared validation for every route that writes campaign memory or removes mission Intel. */
final class MissionFlagFilter {
    static final int MAX_PAYLOAD = 262144;
    static final int MAX_MEGA = 2048;

    private MissionFlagFilter() {}

    static boolean handles(String type) {
        return WorldProgressProtocol.WLD_MEM.equals(type) || WorldStateProtocol.STORY_FLAGS.equals(type)
                || WorldStateProtocol.INTEL_SYNC.equals(type) || SpaceEntitiesProtocol.ENT_MEGA.equals(type);
    }

    static void stamp(MultiplayerMessage m, String peer) {
        m.put("senderPeer", peer);
        m.put("peer", peer);
        if (WorldProgressProtocol.isWorldProgressMessage(m.type) || SpaceEntitiesProtocol.isSpaceEntityMessage(m.type)
                || m.get("origin") != null) {
            m.put("origin", peer);
        }
    }

    /** Returns the sender identity. Incoming messages on the Host are always guest-originated. */
    static String sender(MultiplayerSession session, MultiplayerMessage m) {
        String sender = m.get("senderPeer", "");
        String origin = m.get("origin", "");
        String peer = m.get("peer", "");
        if (session != null && session.isHostSide()) {
            if (!sender.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(sender)) return sender;
            if (!peer.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(peer)) return peer;
            if (!origin.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(origin)) return origin;
            return "unverified-guest";
        }
        if (!sender.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(sender)) return sender;
        if (!origin.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(origin)) return origin;
        if (!peer.isEmpty() && !MultiplayerSession.HOST_PEER_ID.equals(peer)) return peer;
        return MultiplayerSession.HOST_PEER_ID;
    }

    static MultiplayerMessage filter(SectorAPI sector, MultiplayerSession session, MultiplayerMessage m) {
        if (m == null || !handles(m.type)) return m;
        String from = sender(session, m);
        boolean host = MultiplayerSession.HOST_PEER_ID.equals(from);
        try {
            MissionScopeClassifier.refresh(sector);
            MultiplayerMessage out = new MultiplayerMessage(m.type);
            for (String k : m.keys()) {
                String v = m.get(k);
                if (k == null || v == null || k.length() > 64 || v.length() > MAX_PAYLOAD) {
                    return malformed(m, from);
                }
                out.put(k, v);
            }
            if (out.keys().size() > 32) return malformed(m, from);
            for (String k : new String[] {"origin", "senderPeer", "peer"}) {
                if (!SharedMissionProtocol.isValidOptionalId(m.get(k))) return malformed(m, from);
            }
            String seq = m.get("seq");
            if (seq != null) {
                try {
                    if (Long.parseLong(seq) < 0L) return malformed(m, from);
                } catch (NumberFormatException e) {
                    return malformed(m, from);
                }
            }

            int kept = 0;
            int dropped = 0;
            if (WorldProgressProtocol.WLD_MEM.equals(m.type)) {
                List<String> flags = new ArrayList<String>();
                List<String> bounties = new ArrayList<String>();
                for (List<String> f : parse(m.get("f", ""), 4, WorldProgressProtocol.MAX_ENTRIES, ";,|=\n\r")) {
                    String scope = f.get(0).isEmpty() ? "sector" : f.get(0);
                    String key = f.get(1);
                    if (!WorldProgressProtocol.isSyncableScope(scope) || scope.length() > 128
                            || !text(key, 96) || !key.startsWith("$") || key.length() < 2
                            || !validValue(f.get(2), f.get(3), false)) return malformed(m, from);
                    if (!allowedFlag(sector, scope, key, host)) {
                        MissionScopeClassifier.reject(key, from);
                        dropped++;
                    } else if (host && MissionScopeClassifier.isGateUnlock(key)) {
                        // ENT_MEGA carries effective gate access, including access from carrying the Janus Device.
                        dropped++;
                    } else {
                        flags.add(join(f, ";,|=\n\r"));
                        kept++;
                    }
                }
                for (List<String> b : parse(m.get("b", ""), 5, WorldProgressProtocol.MAX_ENTRIES, ";,|=\n\r")) {
                    if (b.get(0).isEmpty() || !text(b.get(0), 512) || !text(b.get(1), 256)
                            || !text(b.get(2), 128) || !text(b.get(3), 128)) return malformed(m, from);
                    String reason = b.get(4);
                    if (!WorldProgressProtocol.REASON_COMPLETED.equals(reason)
                            && !WorldProgressProtocol.REASON_DESTROYED.equals(reason)
                            && !WorldProgressProtocol.REASON_EXPIRED.equals(reason)) return malformed(m, from);
                    boolean allow = true;
                    for (IntelInfoPlugin info : intel(sector)) {
                        if (info != null && !info.isEnded() && b.get(0).equals(progressIntelKey(info))) {
                            allow = allowedRemoval(sector, info, host);
                            break;
                        }
                    }
                    if (allow) {
                        bounties.add(join(b, ";,|=\n\r"));
                        kept++;
                    } else {
                        MissionScopeClassifier.reject(b.get(0), from);
                        dropped++;
                    }
                }
                out.put("f", String.join(";", flags));
                out.put("b", String.join(";", bounties));
            } else if (WorldStateProtocol.STORY_FLAGS.equals(m.type)) {
                List<String> flags = new ArrayList<String>();
                for (List<String> f : parse(m.get("f", ""), 3, WorldStateProtocol.MAX_FLAGS, ";,|:=\n\r")) {
                    String key = f.get(0);
                    if (!text(key, 96) || key.length() < 2 || !key.startsWith("$")
                            || !validValue(f.get(1), f.get(2), true)) return malformed(m, from);
                    if (!allowedFlag(sector, "sector", key, host)) {
                        MissionScopeClassifier.reject(key, from);
                        dropped++;
                    } else if (host && MissionScopeClassifier.isGateUnlock(key)) {
                        // ENT_MEGA carries effective gate access, including access from carrying the Janus Device.
                        dropped++;
                    } else {
                        flags.add(join(f, ";,|:=\n\r"));
                        kept++;
                    }
                }
                out.put("f", String.join(";", flags));
            } else if (WorldStateProtocol.INTEL_SYNC.equals(m.type)) {
                List<String> removed = new ArrayList<String>();
                for (List<String> f : parse(m.get("rm", ""), 1, WorldStateProtocol.MAX_INTEL_KEYS, ";,|:=\n\r")) {
                    String key = f.get(0);
                    if (key.isEmpty() || !text(key, 512)) return malformed(m, from);
                    boolean allow = true;
                    for (IntelInfoPlugin info : intel(sector)) {
                        if (info == null || info.isHidden() || info.shouldRemoveIntel() || info instanceof PartnerIntelPlugin) continue;
                        Set<String> tags = info.getIntelTags(null);
                        if (tags == null) continue;
                        if (!(tags.contains("Bounties") || tags.contains("Missions") || tags.contains("Accepted"))) continue;
                        String faction = info.getFactionForUIColors() == null ? "" : info.getFactionForUIColors().getId();
                        String local = info.getClass().getSimpleName() + "|" + faction + "|" + tags.size();
                        if (key.equals(local)) {
                            allow = allowedRemoval(sector, info, host);
                            break;
                        }
                    }
                    if (allow) {
                        removed.add(join(f, ";,|:=\n\r"));
                        kept++;
                    } else {
                        MissionScopeClassifier.reject(key, from);
                        dropped++;
                    }
                }
                out.put("rm", String.join(";", removed));
            } else if (SpaceEntitiesProtocol.ENT_MEGA.equals(m.type)) {
                List<String> flags = new ArrayList<String>();
                for (List<String> f : parse(m.get("f", ""), 4, MAX_MEGA, ",;")) {
                    String entity = f.get(0), loc = f.get(1), key = f.get(2), value = f.get(3);
                    if (entity.isEmpty() || !text(entity, 128) || !text(loc, 128)
                            || !text(key, 96) || key.length() < 2 || !key.startsWith("$")
                            || !text(value, 96)) return malformed(m, from);
                    if (MissionScopeClassifier.isGateUnlock(key)
                            && (!"_sector".equals(entity) || (!"0".equals(value) && !"1".equals(value)))) {
                        return malformed(m, from);
                    }
                    String low = key.toLowerCase(java.util.Locale.ROOT);
                    if (low.startsWith("$mp") || low.startsWith("$coop") || low.startsWith("$multiplayer")) {
                        return malformed(m, from);
                    }
                    if (!host || ("_sector".equals(entity) && MissionScopeClassifier.isPersonalKey(sector, key))) {
                        MissionScopeClassifier.reject(key, from);
                        dropped++;
                    } else {
                        flags.add(join(f, ",;"));
                        kept++;
                    }
                }
                out.put("f", String.join(";", flags));
            }
            if (dropped > 0 && kept == 0) return null;
            return out;
        } catch (IllegalArgumentException e) {
            return malformed(m, from);
        } catch (RuntimeException e) {
            Global.getLogger(MissionFlagFilter.class).warn("Multiplayer: rejected " + m.type
                    + " after validation error: " + e.getClass().getSimpleName());
            return null;
        }
    }

    static boolean allowedFlag(SectorAPI sector, String scope, String key, boolean host) {
        if ("sector".equals(scope)) {
            if (!host && MissionScopeClassifier.isQuarantined(sector, key)) return false;
            if (MissionScopeClassifier.isPersonalKey(sector, key)) return false;
        } else if (!host && MissionScopeClassifier.isQuarantined(sector, key)) {
            // Prevent a guest from writing the same protected key through another memory scope.
            return false;
        }
        return true;
    }

    static boolean allowedRemoval(SectorAPI sector, IntelInfoPlugin info, boolean host) {
        if (info instanceof SharedMissionIntelPlugin || info instanceof PartnerIntelPlugin) return false;
        MissionScope scope = MissionScopeClassifier.classify(sector, info);
        if (scope == MissionScope.STORYLINE_GLOBAL) return host;
        if (scope == MissionScope.SHARED_WORLD_EVENT) return true;
        // Ordinary tagged bounty Intel can be completed by any player; personal contracts stay local.
        Set<String> tags = info.getIntelTags(null);
        return !(info instanceof com.fs.starfarer.api.impl.campaign.missions.hub.BaseHubMission)
                && !(info instanceof com.fs.starfarer.api.impl.campaign.intel.BaseMissionIntel)
                && tags != null && tags.contains("Bounties");
    }

    private static List<IntelInfoPlugin> intel(SectorAPI sector) {
        if (sector == null || sector.getIntelManager() == null || sector.getIntelManager().getIntel() == null) {
            return new ArrayList<IntelInfoPlugin>();
        }
        return new ArrayList<IntelInfoPlugin>(sector.getIntelManager().getIntel());
    }

    private static String progressIntelKey(IntelInfoPlugin intel) {
        SectorEntityToken loc = intel.getMapLocation(null);
        String entId = loc != null && loc.getId() != null ? loc.getId() : "";
        String sort = intel.getSortString() != null ? intel.getSortString() : "";
        return intel.getClass().getSimpleName() + "|" + entId + "|" + sort;
    }

    private static MultiplayerMessage malformed(MultiplayerMessage m, String from) {
        Global.getLogger(MissionFlagFilter.class).warn("Multiplayer: mission-quarantine reject malformed "
                + MissionScopeClassifier.clean(m.type) + " from=" + MissionScopeClassifier.clean(from));
        return null;
    }

    static boolean text(String s, int max) {
        if (s == null || s.length() > max) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) return false;
        }
        return true;
    }

    private static boolean validValue(String type, String value, boolean worldState) {
        if (value == null || value.length() > 512) return false;
        String t = worldState ? type : type.toLowerCase(java.util.Locale.ROOT);
        if (!worldState && !type.equals(type.toUpperCase(java.util.Locale.ROOT))) return false;
        try {
            if ("b".equals(t)) {
                return "1".equals(value) || "0".equals(value)
                        || "true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value);
            }
            if ("i".equals(t)) {
                if (worldState) Long.parseLong(value); else Integer.parseInt(value);
                return true;
            }
            if ("f".equals(t)) {
                WireCodec.parseFiniteFloat(value);
                return true;
            }
            if ("s".equals(t)) return value.indexOf((char) 0) < 0;
            if ("u".equals(t)) return value.isEmpty();
            return false;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static List<List<String>> parse(String raw, int fields, int max, String escapes) {
        List<List<String>> out = new ArrayList<List<String>>();
        if (raw == null || raw.isEmpty()) return out;
        if (raw.length() > MAX_PAYLOAD) throw new IllegalArgumentException("payload too large");
        List<String> records = WireCodec.splitChar(raw, ';');
        if (records.size() > max) throw new IllegalArgumentException("too many entries");
        for (String rec : records) {
            List<String> parts = fields == 1 ? java.util.Collections.singletonList(rec) : WireCodec.splitChar(rec, ',');
            if (parts.size() != fields) throw new IllegalArgumentException("invalid entry");
            List<String> decoded = new ArrayList<String>();
            for (String p : parts) decoded.add(WireCodec.unescapePercent(p, escapes));
            out.add(decoded);
        }
        return out;
    }

    private static String join(List<String> fields, String escapes) {
        List<String> out = new ArrayList<String>();
        for (String f : fields) out.add(WireCodec.escapePercent(f, escapes));
        return String.join(",", out);
    }
}
