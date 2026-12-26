package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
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
import com.makethefuture.multiplayer.net.SharedFleetProtocol.Snapshot;

/**
 * Fix 8: on a rider's Fleet screen, gray out the Mothball and Scuttle buttons up front while a
 * human-piloted ship (the Host flagship, the rider's own ship, or another rider's ship) is selected,
 * instead of letting the click happen and reverting it afterwards. The server-side guardrails in
 * {@link SharedFleetMirrorController} stay unchanged as the authority.
 *
 * <p>Vanilla Fleet-screen rows are {@code com.fs.starfarer.coreui.E}; each row owns a button bar
 * {@code E$o} whose icon buttons use renderer {@code E$Oo} with {@code getAction()} returning the
 * {@code E$oo} enum (MOTHBALL, SCUTTLE, ...). All vanilla access uses {@link MethodHandles} only.
 */
final class FleetScreenButtonGuard {
    private static final String ROW_CLASS = "com.fs.starfarer.coreui.E";
    private static final String RENDERER_CLASS = "com.fs.starfarer.coreui.E$Oo";
    private static final String ACTION_ENUM = "com.fs.starfarer.coreui.E$oo";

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
        boolean selected = false;
        try {
            Object sel = MethodHandles.publicLookup().findVirtual(row.getClass(), "isSelected",
                    MethodType.methodType(boolean.class)).invoke(row);
            selected = Boolean.TRUE.equals(sel);
        } catch (Throwable ignored) {}
        FleetMemberAPI member = null;
        try {
            Class<?> memberType = Class.forName("com.fs.starfarer.campaign.fleet.FleetMember", false,
                    row.getClass().getClassLoader());
            Object m = MethodHandles.publicLookup().findVirtual(row.getClass(), "getMember",
                    MethodType.methodType(memberType)).invoke(row);
            if (m instanceof FleetMemberAPI) member = (FleetMemberAPI) m;
        } catch (Throwable ignored) {}

        boolean protect = selected && member != null && isProtected(member, hostFlagId, riderShips);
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

    private void setMothballScuttle(Object row, boolean enabled) {
        List<?> rowKids = children(row);
        if (rowKids == null) return;
        for (Object bar : rowKids) {
            if (bar == null || !bar.getClass().getName().startsWith(ROW_CLASS + "$")) continue;
            List<?> btns = children(bar);
            if (btns == null) continue;
            for (Object b : btns) {
                if (!(b instanceof ButtonAPI)) continue;
                String action = actionName(b);
                if ("MOTHBALL".equals(action) || "SCUTTLE".equals(action)) {
                    ButtonAPI btn = (ButtonAPI) b;
                    if (!enabled || btn.isEnabled()) btn.setEnabled(enabled);
                }
            }
        }
    }

    private String actionName(Object button) {
        try {
            MethodHandles.Lookup l = MethodHandles.publicLookup();
            ClassLoader cl = button.getClass().getClassLoader();
            Class<?> rendererType = Class.forName("com.fs.starfarer.ui.n$Oo", false, cl);
            Object renderer = l.findVirtual(button.getClass(), "getRenderer", MethodType.methodType(rendererType)).invoke(button);
            if (renderer == null) return "";
            if (!RENDERER_CLASS.equals(renderer.getClass().getName())) {
                // Icon buttons wrap the action renderer: Stringnew.private.super() returns the inner renderer.
                try {
                    Class<?> innerType = Class.forName("com.fs.starfarer.ui.Stringnew$o", false, cl);
                    renderer = l.findVirtual(renderer.getClass(), "private.super", MethodType.methodType(innerType)).invoke(renderer);
                } catch (Throwable t) {
                    return "";
                }
            }
            if (renderer == null || !RENDERER_CLASS.equals(renderer.getClass().getName())) return "";
            Class<?> actionEnum = Class.forName(ACTION_ENUM, false, cl);
            Object action = l.findVirtual(renderer.getClass(), "getAction", MethodType.methodType(actionEnum)).invoke(renderer);
            return action instanceof Enum ? ((Enum<?>) action).name() : "";
        } catch (Throwable t) {
            return "";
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

    private List<?> children(Object panel) {
        if (!(panel instanceof UIPanelAPI)) return null;
        Class<?> cls = panel.getClass();
        MethodHandle mh = childrenCache.get(cls);
        if (mh == null && !childrenCache.containsKey(cls)) {
            try {
                mh = MethodHandles.publicLookup().findVirtual(cls, "getChildrenCopy", MethodType.methodType(List.class));
            } catch (Throwable t) {
                try {
                    mh = MethodHandles.publicLookup().findVirtual(cls, "getChildrenCopy2", MethodType.methodType(List.class));
                } catch (Throwable ignored) {
                    mh = null;
                }
            }
            childrenCache.put(cls, mh);
        }
        if (mh == null) return null;
        try {
            Object res = mh.invoke(panel);
            return res instanceof List ? (List<?>) res : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
