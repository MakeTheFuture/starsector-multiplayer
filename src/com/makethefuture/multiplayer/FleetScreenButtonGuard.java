package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;
import com.makethefuture.multiplayer.net.RiderProtocol;
import com.makethefuture.multiplayer.net.SharedFleetProtocol;

/**
 * On a rider's Fleet screen, grays out the Mothball and Scuttle buttons up front on every
 * human-piloted ship row (the Host flagship, the rider's own ship, or another rider's ship),
 * instead of letting the click happen and reverting it afterwards. The server-side guardrails in
 * {@link SharedFleetMirrorController} stay unchanged as the authority.
 *
 * <p>Vanilla Fleet-screen rows are public {@code com.fs.starfarer.coreui.E}; each row owns a button
 * bar {@code E$o} whose {@link ButtonAPI} children are added in fixed order:
 * {@code [0]=REFIT, [1]=SUSPEND_REPAIRS, [2]=MOTHBALL, [3]=SCUTTLE, [4]=MORE_INFO} (plus an optional
 * {@code [5]=GIVE/SELL} in market/storage mode; buy/take rows have only 2 buttons).
 * Calling public {@link ButtonAPI#setEnabled(boolean)} drives vanilla {@code E$Oo.renderImpl}'s
 * native disabled dimming without ever touching package-private {@code E$Oo} or forbidden reflection.
 */
final class FleetScreenButtonGuard {
    private static final String ROW_CLASS = "com.fs.starfarer.coreui.E";
    static final String ACTION_MOTHBALL = "MOTHBALL";
    static final String ACTION_SCUTTLE = "SCUTTLE";
    static final int MOTHBALL_BUTTON_INDEX = 2;
    static final int SCUTTLE_BUTTON_INDEX = 3;
    static final int MIN_FLEET_ROW_BUTTONS = 5;

    private static final FleetScreenButtonGuard INSTANCE = new FleetScreenButtonGuard();
    static FleetScreenButtonGuard get() { return INSTANCE; }

    /** Rows whose Mothball/Scuttle buttons we disabled, so vanilla state can be restored afterwards. */
    private final Map<Object, Boolean> disabledRows = new IdentityHashMap<Object, Boolean>();
    private final Map<Class<?>, MethodHandle> childrenCache = new IdentityHashMap<Class<?>, MethodHandle>();

    private FleetScreenButtonGuard() {}

    void advance(SectorAPI sector, MultiplayerSession session, SharedFleetMirrorController mirror) {
        try {
            boolean riderGuard = sector != null && session != null && mirror != null
                    && mirror.sharedFleetActive(session) && !session.isHostSide()
                    && RiderFleetController.get().isLocalRider() && fleetTabOpen(sector);
            if (!riderGuard) {
                restoreAll();
                return;
            }
            UIPanelAPI screen = Global.getSettings().getScreenPanel();
            if (screen == null) { restoreAll(); return; }

            String hostFlagId = mirror.riderBaselineFlagshipId();
            CampaignFleetAPI fleet = sector.getPlayerFleet();
            if (hostFlagId.isEmpty() && fleet != null && fleet.getFlagship() != null && fleet.getFlagship().getId() != null) {
                hostFlagId = fleet.getFlagship().getId();
            }
            Set<String> riderShips = mirror.activeRiderShipIdsForGuard(session);

            IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<Object, Boolean>();
            IdentityHashMap<Object, Boolean> present = new IdentityHashMap<Object, Boolean>();
            Deque<Object> stack = new ArrayDeque<Object>();
            stack.push(screen);
            int guard = 0;
            while (!stack.isEmpty() && guard++ < 4000) {
                Object comp = stack.pop();
                if (comp == null || seen.containsKey(comp)) continue;
                seen.put(comp, Boolean.TRUE);
                if (ROW_CLASS.equals(comp.getClass().getName())) {
                    present.put(comp, Boolean.TRUE);
                    applyToRow(comp, hostFlagId, riderShips);
                    continue;
                }
                List<?> kids = children(comp);
                if (kids != null) for (Object k : kids) if (k != null) stack.push(k);
            }
            // Rows that disappeared (screen rebuilt) need no restore; just forget them.
            disabledRows.keySet().retainAll(present.keySet());
        } catch (Throwable t) {
            // Never let UI decoration break the campaign.
        }
    }

    private static boolean fleetTabOpen(SectorAPI sector) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            return ui != null && ui.getCurrentCoreTab() == CoreUITabId.FLEET;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void applyToRow(Object row, String hostFlagId, Set<String> riderShips) throws Throwable {
        FleetMemberAPI member = null;
        try {
            Class<?> memberType = Class.forName("com.fs.starfarer.campaign.fleet.FleetMember", false,
                    row.getClass().getClassLoader());
            Object m = MethodHandles.publicLookup().findVirtual(row.getClass(), "getMember",
                    MethodType.methodType(memberType)).invoke(row);
            if (m instanceof FleetMemberAPI) member = (FleetMemberAPI) m;
        } catch (Throwable ignored) {}

        boolean protect = member != null && isProtected(member, hostFlagId, riderShips);
        if (protect) {
            setMothballScuttle(row, false);
            disabledRows.put(row, Boolean.TRUE);
        } else if (disabledRows.remove(row) != null) {
            // Let vanilla recompute its own enabled state for this row.
            try {
                MethodHandles.publicLookup().findVirtual(row.getClass(), "updateAllButtonStatus",
                        MethodType.methodType(void.class)).invoke(row);
            } catch (Throwable ignored) {}
        }
    }

    static boolean isProtected(FleetMemberAPI m, String hostFlagId, Set<String> riderShips) {
        String id = m.getId() == null ? "" : m.getId();
        if (SharedFleetProtocol.isHumanPilotedShip(id, hostFlagId, riderShips)) return true;
        try {
            if (m.isFlagship() && (hostFlagId == null || hostFlagId.isEmpty())) return true;
            PersonAPI c = m.getCaptain();
            if (c != null) {
                if (c.isPlayer()) return true;
                if (RiderProtocol.isRiderOfficerIdentity(c.getId(), null)) return true;
            }
        } catch (RuntimeException ignored) {}
        return false;
    }

    /** Pure helper: disables or enables Mothball (index 2) and Scuttle (index 3) in a Fleet-row button list. */
    static int applyEnabledToButtonBar(List<ButtonAPI> buttons, boolean enabled) {
        if (buttons == null || buttons.size() < MIN_FLEET_ROW_BUTTONS) return 0;
        int changed = 0;
        ButtonAPI mothball = buttons.get(MOTHBALL_BUTTON_INDEX);
        if (mothball != null && mothball.isEnabled() != enabled) {
            mothball.setEnabled(enabled);
            changed++;
        }
        ButtonAPI scuttle = buttons.get(SCUTTLE_BUTTON_INDEX);
        if (scuttle != null && scuttle.isEnabled() != enabled) {
            scuttle.setEnabled(enabled);
            changed++;
        }
        return changed;
    }

    private void setMothballScuttle(Object row, boolean enabled) {
        List<?> rowKids = children(row);
        if (rowKids == null) return;
        for (Object bar : rowKids) {
            if (bar == null || !bar.getClass().getName().startsWith(ROW_CLASS + "$")) continue;
            List<?> raw = children(bar);
            if (raw == null || raw.size() < MIN_FLEET_ROW_BUTTONS) continue;
            List<ButtonAPI> buttons = new ArrayList<ButtonAPI>(raw.size());
            for (Object b : raw) {
                if (b instanceof ButtonAPI) buttons.add((ButtonAPI) b);
            }
            applyEnabledToButtonBar(buttons, enabled);
        }
    }

    private void restoreAll() {
        if (disabledRows.isEmpty()) return;
        for (Object row : disabledRows.keySet()) {
            try {
                MethodHandles.publicLookup().findVirtual(row.getClass(), "updateAllButtonStatus",
                        MethodType.methodType(void.class)).invoke(row);
            } catch (Throwable ignored) {}
        }
        disabledRows.clear();
    }

    private List<?> children(Object comp) {
        Class<?> cls = comp.getClass();
        MethodHandle mh = childrenCache.get(cls);
        if (mh == null && !childrenCache.containsKey(cls)) {
            try {
                mh = MethodHandles.publicLookup().findVirtual(cls, "getChildrenCopy", MethodType.methodType(List.class));
            } catch (Throwable ignored) {
                mh = null;
            }
            childrenCache.put(cls, mh);
        }
        if (mh == null) return null;
        try {
            Object r = mh.invoke(comp);
            return (r instanceof List) ? (List<?>) r : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
