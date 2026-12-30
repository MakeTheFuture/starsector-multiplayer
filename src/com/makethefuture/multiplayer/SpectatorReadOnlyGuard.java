package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.CoreUITabId;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.ui.ButtonAPI;
import com.fs.starfarer.api.ui.UIPanelAPI;

/**
 * UI-level read-only guard for 1.1.0 Spectator Mode.
 * Allows Spectators to view markets, submarkets, planets, colonies, Comm Directory, Fleet, and Cargo
 * cleanly, while disabling mutating buttons (Confirm, Buy, Sell, Jettison, Take all, Establish a colony,
 * Build, Upgrade, Survey, Scuttle, Mothball, Dismiss, etc.) via public {@link ButtonAPI#setEnabled(boolean)}.
 * Host-side authority ({@link SessionAuthorityPolicy}) remains the final server-side enforcement layer.
 */
public final class SpectatorReadOnlyGuard {
    private static final SpectatorReadOnlyGuard INSTANCE = new SpectatorReadOnlyGuard();
    public static SpectatorReadOnlyGuard get() { return INSTANCE; }

    private final Map<ButtonAPI, Boolean> disabledButtons = new IdentityHashMap<ButtonAPI, Boolean>();
    private final Map<Class<?>, MethodHandle> childrenCache = new IdentityHashMap<Class<?>, MethodHandle>();

    public SpectatorReadOnlyGuard() {}

    /**
     * Pure: returns true when a UI button label represents a mutating market, trade, cargo, planet,
     * colony, or fleet action that must be disabled in read-only Spectator Mode.
     * Read-only navigation & viewing buttons (Open Market, Comm Directory, Cancel, Close, Leave, etc.)
     * return false so Spectators can browse cleanly.
     */
    public static boolean isMutatingButtonLabel(String rawLabel) {
        if (rawLabel == null) return false;
        String t = rawLabel.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) return false;

        // Explicit read-only viewing / navigation allowlist (never disable these)
        if (t.equals("cancel") || t.equals("close") || t.equals("leave") || t.equals("back")
                || t.equals("continue") || t.equals("done") || t.equals("ok")
                || t.equals("open market") || t.equals("black market") || t.equals("military")
                || t.equals("storage") || t.equals("comm directory") || t.equals("overview")
                || t.equals("colonies") || t.equals("fleet") || t.equals("cargo")
                || t.equals("intel") || t.equals("map") || t.equals("more info")
                || t.equals("compare") || t.equals("sort") || t.equals("filter")
                || t.equals("skills") || t.equals("character")) {
            return false;
        }

        // Exact or prefix matches for mutating trade / market / cargo / planet / colony / fleet buttons
        if (t.equals("confirm") || t.startsWith("confirm ")
                || t.equals("take all") || t.startsWith("take all ")
                || t.equals("jettison") || t.startsWith("jettison ")
                || t.equals("buy") || t.startsWith("buy ")
                || t.equals("sell") || t.startsWith("sell ")
                || t.equals("lay in") || t.startsWith("lay in ")
                || t.equals("establish a colony") || t.startsWith("establish colony")
                || t.equals("build") || t.startsWith("build ")
                || t.equals("upgrade") || t.startsWith("upgrade ")
                || t.equals("downgrade") || t.startsWith("downgrade ")
                || t.equals("shutdown") || t.equals("shut down") || t.startsWith("shut down ")
                || t.equals("demolish") || t.startsWith("demolish ")
                || t.equals("abandon") || t.startsWith("abandon ")
                || t.equals("survey") || t.startsWith("survey ")
                || t.equals("stabilize") || t.startsWith("stabilize ")
                || t.equals("hazard pay") || t.startsWith("hazard pay")
                || t.equals("free port") || t.startsWith("free port")
                || t.equals("scuttle") || t.startsWith("scuttle ")
                || t.equals("mothball") || t.startsWith("mothball ")
                || t.equals("dismiss") || t.startsWith("dismiss ")
                || t.equals("auto-assign") || t.startsWith("auto-assign")
                || t.equals("make flagship") || t.startsWith("make flagship")
                || t.equals("unlock") || t.startsWith("unlock ")
                || t.equals("transfer") || t.startsWith("transfer ")
                || t.equals("trade") || t.startsWith("trade ")
                || t.equals("pay") || t.startsWith("pay ")
                || t.equals("install") || t.startsWith("install ")
                || t.equals("strip") || t.startsWith("strip ")
                || t.equals("restore") || t.startsWith("restore ")
                || t.equals("refit") || t.startsWith("refit ")) {
            return true;
        }
        return false;
    }

    public void advance(SectorAPI sector, MultiplayerSession session) {
        try {
            boolean active = sector != null && session != null && session.isLinked()
                    && !session.isHostSide() && session.isLocalSpectator()
                    && guardedSurfaceOpen(sector);
            if (!active) {
                restoreAll();
                return;
            }
            UIPanelAPI screen = Global.getSettings() == null ? null : Global.getSettings().getScreenPanel();
            if (screen == null) {
                restoreAll();
                return;
            }
            List<ButtonAPI> found = new ArrayList<ButtonAPI>();
            IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<Object, Boolean>();
            Deque<Object> stack = new ArrayDeque<Object>();
            stack.push(screen);
            int guard = 0;
            while (!stack.isEmpty() && guard++ < 5000) {
                Object comp = stack.pop();
                if (comp == null || seen.containsKey(comp)) continue;
                seen.put(comp, Boolean.TRUE);
                if (comp instanceof ButtonAPI) {
                    found.add((ButtonAPI) comp);
                }
                List<?> kids = children(comp);
                if (kids != null) {
                    for (Object k : kids) {
                        if (k != null) stack.push(k);
                    }
                }
            }
            IdentityHashMap<ButtonAPI, Boolean> present = new IdentityHashMap<ButtonAPI, Boolean>();
            for (ButtonAPI b : found) present.put(b, Boolean.TRUE);
            disabledButtons.keySet().retainAll(present.keySet());
            applyToButtons(found);
        } catch (Throwable ex) {
            DiagnosticLog.warn(SpectatorReadOnlyGuard.class, "applying spectator button restrictions", ex);
        }
    }

    /** Pure/testable batch application: disables mutating buttons and remembers them for restoreAll(). */
    public int applyToButtons(Collection<ButtonAPI> buttons) {
        if (buttons == null || buttons.isEmpty()) return 0;
        int count = 0;
        for (ButtonAPI b : buttons) {
            if (b == null) continue;
            String label = null;
            try { label = b.getText(); } catch (RuntimeException ignored) {}
            if (isMutatingButtonLabel(label)) {
                try {
                    if (b.isEnabled()) {
                        b.setEnabled(false);
                        disabledButtons.put(b, Boolean.TRUE);
                        count++;
                    }
                } catch (RuntimeException ignored) {}
            }
        }
        return count;
    }

    public void restoreAll() {
        if (disabledButtons.isEmpty()) return;
        for (ButtonAPI b : new ArrayList<ButtonAPI>(disabledButtons.keySet())) {
            try { b.setEnabled(true); } catch (RuntimeException ignored) {}
        }
        disabledButtons.clear();
    }

    private static boolean guardedSurfaceOpen(SectorAPI sector) {
        try {
            CampaignUIAPI ui = sector.getCampaignUI();
            if (ui == null) return false;
            CoreUITabId tab = ui.getCurrentCoreTab();
            if (tab == CoreUITabId.CARGO || tab == CoreUITabId.FLEET
                    || tab == CoreUITabId.REFIT || tab == CoreUITabId.OUTPOSTS) {
                return true;
            }
            return ui.getCurrentInteractionDialog() != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Sandbox-safe resolution of {@code getChildrenCopy()} across public and non-public Starsector UI
     * subclasses without {@code java.lang.reflect} or {@code IllegalAccessException} log spam.
     */
    public static MethodHandle resolveChildrenHandle(Class<?> cls) {
        if (cls == null) return null;
        try {
            GameClassMetadata.Member m = GameClassMetadata.findMethod(cls, "getChildrenCopy", 0);
            if (m != null) {
                return GameClassMetadata.bind(cls, m);
            }
        } catch (ReflectiveOperationException ignored) {
            // Fall through to live hierarchy lookup (e.g., synthetic or test classes).
        }
        Deque<Class<?>> queue = new ArrayDeque<Class<?>>();
        java.util.Set<Class<?>> seen = new java.util.HashSet<Class<?>>();
        queue.add(cls);
        MethodType listType = MethodType.methodType(List.class);
        while (!queue.isEmpty()) {
            Class<?> k = queue.removeFirst();
            if (!seen.add(k)) continue;
            try {
                return MethodHandles.publicLookup().findVirtual(k, "getChildrenCopy", listType);
            } catch (NoSuchMethodException ignored) {
                // Continue walking superclasses and interfaces.
            } catch (IllegalAccessException e) {
                try {
                    return MethodHandles.privateLookupIn(k, MethodHandles.lookup())
                            .findVirtual(k, "getChildrenCopy", listType);
                } catch (ReflectiveOperationException ignored) {
                    // Continue walking superclasses and interfaces.
                }
            }
            if (k.getSuperclass() != null) queue.addLast(k.getSuperclass());
            java.util.Collections.addAll(queue, k.getInterfaces());
        }
        return null;
    }

    private List<?> children(Object comp) {
        if (comp instanceof UIPanelAPI) {
            try {
                List<?> kids = ((UIPanelAPI) comp).getChildrenCopy2();
                if (kids != null) return kids;
            } catch (RuntimeException ignored) {
                // Fall back to getChildrenCopy handle below.
            }
        }
        Class<?> cls = comp.getClass();
        MethodHandle mh = childrenCache.get(cls);
        if (mh == null && !childrenCache.containsKey(cls)) {
            mh = resolveChildrenHandle(cls);
            childrenCache.put(cls, mh);
        }
        if (mh == null) return null;
        try {
            Object r = mh.invoke(comp);
            return (r instanceof List) ? (List<?>) r : null;
        } catch (Throwable ex) {
            DiagnosticLog.warn(SpectatorReadOnlyGuard.class, "reading UI child components", ex);
            return null;
        }
    }
}
