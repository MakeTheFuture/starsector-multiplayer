import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.makethefuture.multiplayer.net.MultiplayerMessage;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.RiderProtocol.RiderOfficerSync;

public class RiderOfficerCharacterTest {
    static int pass = 0, fail = 0;
    static void check(boolean ok, String what) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (ok) pass++; else fail++;
    }

    public static void main(String[] a) {
        check(RiderProtocol.isPersonalCombatSkill(true, true, 1f), "combat officer skill level 1 kept");
        check(RiderProtocol.isPersonalCombatSkill(true, true, 2f), "elite combat officer skill kept");
        check(!RiderProtocol.isPersonalCombatSkill(true, false, 2f), "fleet-wide/admiral skill filtered out");
        check(!RiderProtocol.isPersonalCombatSkill(true, true, 0f), "unlearned combat skill filtered out");
        check(!RiderProtocol.isPersonalCombatSkill(false, true, 1f), "unknown skill spec filtered out");

        Map<String, Float> local = new LinkedHashMap<String, Float>();
        Object[][] rows = {
            {"helmsmanship", Boolean.TRUE, Float.valueOf(2f)}, {"target_analysis", Boolean.TRUE, Float.valueOf(1f)},
            {"mod_custom_gunnery", Boolean.TRUE, Float.valueOf(1f)}, {"officer_training", Boolean.FALSE, Float.valueOf(1f)},
            {"navigation", Boolean.FALSE, Float.valueOf(1f)}, {"bulk_transport", Boolean.FALSE, Float.valueOf(2f)},
            {"damage_control", Boolean.TRUE, Float.valueOf(0f)}
        };
        for (Object[] r : rows) {
            if (RiderProtocol.isPersonalCombatSkill(true, ((Boolean) r[1]).booleanValue(), ((Float) r[2]).floatValue())) {
                local.put((String) r[0], (Float) r[2]);
            }
        }
        check(local.size() == 3 && local.containsKey("helmsmanship") && local.containsKey("mod_custom_gunnery"),
                "filter keeps only personal combat skills including modded ones -> " + local.keySet());
        check(!local.containsKey("officer_training") && !local.containsKey("navigation") && !local.containsKey("bulk_transport"),
                "fleet-wide skills never leak onto rider officer");

        RiderOfficerSync s = new RiderOfficerSync();
        s.riderPeerId = "peer-3";
        s.nodeId = "node|abc=1";
        s.displayName = "Ada | Rider";
        s.portraitId = "graphics/portraits/portrait_pilot_female01.png";
        s.personality = "aggressive";
        s.level = 7;
        s.combatSkills.putAll(local);
        MultiplayerMessage wire = MultiplayerMessage.decode(s.toMessage("host").encode());
        check(RiderProtocol.RIDER_OFFICER_SYNC.equals(wire.type), "message type survives wire encode/decode");
        check(RiderProtocol.isRiderMessage(wire.type), "RIDER_OFFICER_SYNC routed as rider message");
        RiderOfficerSync d = RiderOfficerSync.fromMessage(wire);
        check("peer-3".equals(d.riderPeerId), "peerId round trip");
        check("node|abc=1".equals(d.nodeId), "nodeId with separators round trip");
        check("Ada | Rider".equals(d.displayName), "display name round trip");
        check(s.portraitId.equals(d.portraitId), "portrait round trip");
        check("aggressive".equals(d.personality), "personality round trip");
        check(d.level == 7, "level round trip");
        check(d.combatSkills.equals(local), "combat skills + levels round trip -> " + d.combatSkills);
        check(Float.valueOf(2f).equals(d.combatSkills.get("helmsmanship")), "elite level 2 preserved");
        check("host".equals(wire.get("to", "")), "sync addressed to Host");
        check("{a=1.0, e=2.0}".equals(RiderProtocol.decodeSkillLevels("a=1~bad~=2~c=x~d=-1~e=5").toString()),
                "malformed skill entries ignored and level clamped to elite");

        check(RiderProtocol.riderOfficerExemptFromCapAndSalary(true, false), "setCaptain-only rider officer is cap-exempt and unpaid");
        check(!RiderProtocol.riderOfficerExemptFromCapAndSalary(true, true), "rider officer leaked into officer pool is not exempt");
        check(!RiderProtocol.riderOfficerExemptFromCapAndSalary(false, false), "addOfficer path is not treated as exempt");
        String id = RiderProtocol.riderOfficerPersonId("node/abc 1");
        check(id.startsWith(RiderProtocol.RIDER_OFFICER_ID_PREFIX) && !id.contains(" ") && !id.contains("/"), "stable sanitized rider officer id -> " + id);
        check(RiderProtocol.isRiderOfficerIdentity(id, null), "rider officer identified by id prefix");
        check(RiderProtocol.isRiderOfficerIdentity("other", "node1"), "rider officer identified by memory flag");
        check(!RiderProtocol.isRiderOfficerIdentity("officer_123", ""), "ordinary officer not identified as rider officer");
        check("$mp_rider_officer_node".equals(RiderProtocol.MEM_RIDER_OFFICER_NODE), "memory flag name");

        List<String> pool = new ArrayList<String>(Arrays.asList("officer_a", id, "officer_b", RiderProtocol.riderOfficerPersonId("n2")));
        Set<String> tagged = new HashSet<String>(Arrays.asList(id));
        List<String> leaked = RiderProtocol.riderOfficersLeakedIntoPool(pool, tagged);
        check(leaked.size() == 2 && leaked.contains(id) && !leaked.contains("officer_a"), "sweep selects only rider officers from pool -> " + leaked);
        check(RiderProtocol.riderOfficersLeakedIntoPool(Arrays.asList("officer_a"), tagged).isEmpty(), "sweep leaves ordinary officers alone");

        check(RiderProtocol.shouldUnassignRiderOfficerOnDisconnect("KEEP"), "cleanup on Keep");
        check(RiderProtocol.shouldUnassignRiderOfficerOnDisconnect("KEEP_MOTHBALL"), "cleanup on Keep & Mothball");
        check(RiderProtocol.shouldUnassignRiderOfficerOnDisconnect("REMOVE"), "cleanup on Remove");

        check(com.makethefuture.multiplayer.net.WorldStateProtocol.isWorldStateMessage(
                com.makethefuture.multiplayer.net.WorldStateProtocol.MARKET_STATE), "colony MARKET_STATE is a relayed world-state message");

        System.out.println("RiderOfficerCharacterTest: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
