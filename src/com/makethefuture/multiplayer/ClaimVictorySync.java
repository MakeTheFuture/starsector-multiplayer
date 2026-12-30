package com.makethefuture.multiplayer;

import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.CombatTaskManagerAPI;
import com.fs.starfarer.api.combat.DeployedFleetMemberAPI;
import com.fs.starfarer.api.combat.FighterWingAPI;
import com.makethefuture.multiplayer.net.CombatProtocol;

/** Co-op Claim Victory: the battle authority decides availability and performs the shared ending. */
@SuppressWarnings({"unchecked", "rawtypes"})
public final class ClaimVictorySync {
    private static final Logger log = Logger.getLogger(ClaimVictorySync.class);
    private static final String ENGINE = "com.fs.starfarer.combat.CombatEngine";
    private static final String STATE = "com.fs.starfarer.combat.CombatState";
    private static final String FLEET = "com.fs.starfarer.combat.CombatFleetManager";
    private static final String MEMBER = "@deployed-member";
    private static final String TASKS = "com.fs.starfarer.combat.tasks.CombatTaskManager";
    private static final String ORDER = "@combat-order";
    private static final String DIALOG = "@combat-dialog";
    private static final String DEPLOY_DIALOG = "@deploy-dialog";
    private static final String DELEGATE = "@combat-dialog-delegate";
    private static final String ESCAPE = "@combat-menu";
    private static final String PANEL = "@combat-panel";
    private static final String ORDERS_FIELD = "@combat-orders";
    private static final String RETREAT_FIELD = "@combat-retreat";
    private static final String WING = "@fighter-wing";

    interface AftermathSource { CombatProtocol.Aftermath capture(); }

    private final Map<String, MethodHandle> handles = new HashMap<String, MethodHandle>();
    private ClassLoader loader;

    private Object tasks;
    private Map orders;
    private Object retreatOrder;
    private final Map<Object, Object> previousOrders = new IdentityHashMap<Object, Object>();
    private static final Object ABSENT = new Object();
    private boolean mirrored;
    private boolean previousFullRetreat;
    private boolean appliedFullRetreat;
    private Set temporaryReserves;
    private Object temporaryReserve;

    private String publishedBattle;
    private long publishedEpoch = -1L;
    private String publishedState;
    private long publishedAt;
    private long publishSeq;
    private long clientEpoch = -1L;

    private boolean finished;
    private boolean authorityClaimSent;
    private boolean warned;
    private final Map<Object, Hook> hooks = new IdentityHashMap<Object, Hook>();
    private MethodHandle delegateFactory;
    private AftermathSource aftermathSource;

    public ClaimVictorySync() {}

    void setAftermathSource(AftermathSource source) { aftermathSource = source; }
    boolean isAuthorityClaimSent() { return authorityClaimSent; }

    private final Map<String, Class<?>> discovered = new HashMap<String, Class<?>>();

    private Class<?> cls(String name) throws ClassNotFoundException {
        ClassLoader cl = loader != null ? loader : ClaimVictorySync.class.getClassLoader();
        if (!name.startsWith("@")) return Class.forName(name, false, cl);
        Class<?> cached = discovered.get(name);
        if (cached != null) return cached;
        try {
            Class<?> result;
            switch (name) {
                case MEMBER: {
                    GameClassMetadata.Member m = GameClassMetadata.findMethod(cls(TASKS), "getOrdersForFleetMember", 1);
                    if (m == null) throw new NoSuchMethodException("getOrdersForFleetMember");
                    result = GameClassMetadata.methodType(cl, m.desc).parameterType(0);
                    break;
                }
                case ORDER: result = GameDiscovery.combatOrderType(cls(TASKS)); break;
                case ORDER + "$o": result = GameDiscovery.orderKindType(cls(ORDER)); break;
                case DIALOG: result = GameDiscovery.combatEscape(cls(STATE)); break;
                case DELEGATE: result = GameDiscovery.dialogDelegate(cls(DIALOG)); break;
                case PANEL: result = GameClassMetadata.returnType(cls(STATE), "getWidgetPanel"); break;
                case WING: result = GameClassMetadata.returnType(cls(MEMBER), "getWingIfFighter"); break;
                case STATE + "$o": {
                    GameClassMetadata.Member f = null;
                    GameClassMetadata meta = GameClassMetadata.of(cls(STATE));
                    if (meta != null) for (GameClassMetadata.Member candidate : meta.fields) {
                        if (candidate.name.equals("dialogType")) f = candidate;
                    }
                    if (f == null) throw new NoSuchFieldException("dialogType");
                    result = GameClassMetadata.type(cl, f.desc);
                    break;
                }
                case ESCAPE + "$Oo": result = GameClassMetadata.returnType(cls(ESCAPE), "getMode"); break;
                case DEPLOY_DIALOG: {
                    GameClassMetadata.Member f = null;
                    GameClassMetadata meta = GameClassMetadata.of(cls(STATE));
                    if (meta != null) for (GameClassMetadata.Member candidate : meta.fields) {
                        if (candidate.name.equals("fdd")) f = candidate;
                    }
                    if (f == null) throw new NoSuchFieldException("fdd");
                    result = GameClassMetadata.type(cl, f.desc);
                    break;
                }
                default: throw new ClassNotFoundException("Undiscovered combat class " + name);
            }
            discovered.put(name, result);
            return result;
        } catch (ReflectiveOperationException e) {
            throw new ClassNotFoundException("Could not discover combat class " + name, e);
        }
    }

    private static boolean vanilla(CombatEngineAPI e) {
        return e != null && ENGINE.equals(e.getClass().getName());
    }

    private void bind(CombatEngineAPI e) {
        if (e != null) {
            if (loader != e.getClass().getClassLoader()) {
                discovered.clear();
                handles.clear();
                generics.clear();
            }
            loader = e.getClass().getClassLoader();
        }
    }

    private MethodHandle method(String owner, String name, Class<?> ret, Class<?>... params) throws Throwable {
        String key = owner + "#" + name + MethodType.methodType(ret, params).toString();
        MethodHandle h = handles.get(key);
        if (h == null) {
            Class<?> c = cls(owner);
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
            h = l.findVirtual(c, name, MethodType.methodType(ret, params));
            h = h.asSpreader(Object[].class, params.length + 1);
            handles.put(key, h);
        }
        return h;
    }

    private final Map<MethodHandle, MethodHandle> generics = new HashMap<MethodHandle, MethodHandle>();
    private static final MethodType GENERIC = MethodType.methodType(Object.class, Object[].class);

    private Object genericCall(Object o, String owner, String name, Class<?> ret, Class<?>[] params, Object... args) throws Throwable {
        MethodHandle h = method(owner, name, ret, params);
        MethodHandle g = generics.get(h);
        if (g == null) {
            g = h.asType(GENERIC);
            generics.put(h, g);
        }
        Object[] all = new Object[args.length + 1];
        all[0] = o;
        System.arraycopy(args, 0, all, 1, args.length);
        return g.invokeExact(all);
    }

    private Object get(Object o, String owner, String name, Class<?> ret) throws Throwable {
        return genericCall(o, owner, name, ret, new Class<?>[0]);
    }

    private MethodHandle field(String owner, String name, Class<?> type, boolean write) throws Throwable {
        String key = owner + "." + name + (write ? "=set" : "=get");
        MethodHandle h = handles.get(key);
        if (h == null) {
            Class<?> c = cls(owner);
            MethodHandles.Lookup l = MethodHandles.privateLookupIn(c, MethodHandles.lookup());
            if (name.equals(ORDERS_FIELD)) name = GameDiscovery.combatOrders(c).name;
            else if (name.equals(RETREAT_FIELD)) name = GameClassMetadata.backingField(c, "isInFullRetreat", boolean.class).name;
            if (write) h = l.findSetter(c, name, type).asSpreader(Object[].class, 2).asType(GENERIC);
            else h = l.findGetter(c, name, type).asSpreader(Object[].class, 1).asType(GENERIC);
            handles.put(key, h);
        }
        return h;
    }

    private Object read(Object o, String owner, String name, Class<?> type) throws Throwable {
        return field(owner, name, type, false).invokeExact(new Object[]{o});
    }

    private void write(Object o, String owner, String name, Class<?> type, Object value) throws Throwable {
        Object ignored = field(owner, name, type, true).invokeExact(new Object[]{o, value});
    }

    private void warn(Throwable t) {
        if (!warned) {
            warned = true;
            log.warn("Multiplayer: could not synchronize Claim Victory", t);
        }
    }

    private static String bool(boolean b) { return b ? "1" : "0"; }

    public void publish(CombatEngineAPI e, LiveCombatController c, LiveCombatController.Sender out, long now) {
        if (e == null || c == null || c.isPvp() || !c.isAuthority() || !c.isInLiveBattle() || authorityClaimSent) return;
        try {
            bind(e);
            boolean full = !e.isCombatOver() && e.isEnemyInFullRetreat();
            boolean taskRetreat = false;
            boolean reserves = false;
            if (vanilla(e)) {
                Object enemy = get(e, ENGINE, "getEnemyFleetManager", cls(FLEET));
                Object tm = get(e, ENGINE, "getEnemyTaskManager", cls(TASKS));
                if (enemy != null) reserves = !((Collection) get(enemy, FLEET, "getReserves", Set.class)).isEmpty();
                if (tm != null) taskRetreat = (Boolean) get(tm, TASKS, "isInFullRetreat", boolean.class);
            }
            Boolean playerRetreat = null;
            int enemyPoints = -1;
            float enemyPointValue = 0f;
            CombatTaskManagerAPI playerTasks = LiveCombatPlugin.taskManager(e, 0);
            CombatTaskManagerAPI enemyTasks = LiveCombatPlugin.taskManager(e, 1);
            if (playerTasks != null) playerRetreat = Boolean.valueOf(playerTasks.isInFullRetreat());
            if (enemyTasks != null && enemyTasks.getCommandPointsStat() != null) {
                float v = enemyTasks.getCommandPointsStat().getModifiedValue();
                if (Float.isFinite(v)) {
                    enemyPoints = Math.max(0, enemyTasks.getCommandPointsLeft());
                    enemyPointValue = v;
                }
            }
            c.setAuthorityClaimState(full, taskRetreat);
            String state = bool(full) + bool(taskRetreat) + bool(reserves) + "|" + playerRetreat + "|"
                    + enemyPoints + "|" + Float.toString(enemyPointValue);
            String battle = c.getBattleId();
            long epoch = c.getBattleEpoch();
            boolean changed = battle == null || !battle.equals(publishedBattle) || epoch != publishedEpoch
                    || !state.equals(publishedState);
            if (out != null && battle != null && (changed || now - publishedAt >= 1000L || now < publishedAt)) {
                out.send(CombatProtocol.addCommandState(
                        CombatProtocol.claimStateMessage(battle, c.claimLocalPeer(), epoch, ++publishSeq,
                                full, taskRetreat, reserves),
                        playerRetreat, enemyPoints, enemyPointValue));
                publishedBattle = battle;
                publishedEpoch = epoch;
                publishedState = state;
                publishedAt = now;
            }
        } catch (Throwable t) {
            warn(t);
        }
    }

    void applyGuard(CombatEngineAPI e, LiveCombatController c, boolean hold) {
        if (hold) {
            e.setDoNotEndCombat(true);
            if (!c.isPvp() && !c.isAuthority() && c.isClaimVictoryAvailable()) {
                e.setCombatNotOverFor(0f);
                applyRetreat(e, c, true);
            } else {
                e.setCombatNotOverForAtLeast(2f);
                restore(e, false);
            }
        } else if (!c.isPvp() && c.isAuthority()) {
            // A promoted client keeps the retreat state it mirrored, now as the battle authority.
            restore(e, true);
        } else {
            restore(e, false);
        }
    }

    public void applyRetreat(CombatEngineAPI e, LiveCombatController c, boolean full) {
        if (!full) {
            restore(e, false);
            return;
        }
        if (!vanilla(e)) return;
        try {
            bind(e);
            Object enemy = get(e, ENGINE, "getEnemyFleetManager", cls(FLEET));
            Object tm = get(e, ENGINE, "getEnemyTaskManager", cls(TASKS));
            if (enemy == null || tm == null) return;
            if (mirrored && tasks != tm) restore(e, false);
            if (!mirrored) {
                tasks = tm;
                orders = (Map) read(tm, TASKS, ORDERS_FIELD, Map.class);
                previousFullRetreat = (Boolean) get(tm, TASKS, "isInFullRetreat", boolean.class);
                Class<?> enumClass = cls(ORDER + "$o");
                MethodHandle valueOf = MethodHandles.privateLookupIn(enumClass, MethodHandles.lookup())
                        .findStatic(enumClass, "valueOf", MethodType.methodType(enumClass, String.class));
                Object retreat = valueOf.asType(MethodType.methodType(Object.class, String.class)).invokeExact("RETREAT");
                MethodHandle ctor = MethodHandles.privateLookupIn(cls(ORDER), MethodHandles.lookup())
                        .findConstructor(cls(ORDER), MethodType.methodType(void.class, enumClass, boolean.class));
                retreatOrder = ctor.asType(MethodType.methodType(Object.class, Object.class, boolean.class))
                        .invokeExact(retreat, false);
                mirrored = true;
            }
            Collection enemyReserves = (Collection) get(enemy, FLEET, "getReserves", Set.class);
            boolean wantTaskRetreat = c.isClaimEnemyTaskRetreat() || !enemyReserves.isEmpty();
            if (wantTaskRetreat) {
                write(tm, TASKS, RETREAT_FIELD, boolean.class, Boolean.TRUE);
                appliedFullRetreat = true;
            } else if (appliedFullRetreat) {
                write(tm, TASKS, RETREAT_FIELD, boolean.class, Boolean.valueOf(previousFullRetreat));
                appliedFullRetreat = false;
            }

            Collection deployed = (Collection) get(enemy, FLEET, "getDeployed", Set.class);
            Set<Object> present = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
            for (Object d : deployed) {
                if (d == null) continue;
                DeployedFleetMemberAPI dm = (DeployedFleetMemberAPI) d;
                if (dm.isFighterWing()) {
                    Object wing = get(d, MEMBER, "getWingIfFighter", cls(WING));
                    if (wing != null && !((FighterWingAPI) wing).getSpec().hasTag("independent_of_carrier")) continue;
                }
                present.add(d);
                Object current = genericCall(tm, TASKS, "getOrdersForFleetMember", cls(ORDER),
                        new Class<?>[]{cls(MEMBER)}, d);
                if (isRetreat(current)) continue;
                Object stored = orders.get(d);
                if (!previousOrders.containsKey(d)) previousOrders.put(d, stored == null ? ABSENT : stored);
                orders.put(d, retreatOrder);
            }
            for (Iterator<Map.Entry<Object, Object>> it = previousOrders.entrySet().iterator(); it.hasNext();) {
                Map.Entry<Object, Object> entry = it.next();
                if (!present.contains(entry.getKey())) {
                    restoreOrder(entry.getKey(), entry.getValue());
                    it.remove();
                }
            }

            Object player = get(e, ENGINE, "getPlayerFleetManager", cls(FLEET));
            if (player != null) {
                Set reserves = (Set) get(player, FLEET, "getReserves", Set.class);
                Collection playerDeployed = (Collection) get(player, FLEET, "getDeployed", Set.class);
                boolean realReserves = reserves.size() > (temporaryReserves == reserves && reserves.contains(temporaryReserve) ? 1 : 0);
                if (!playerDeployed.isEmpty() || realReserves) {
                    removeTemporaryReserve();
                } else if (temporaryReserve == null) {
                    Object candidate = findReserveCandidate(player, enemy);
                    if (candidate != null) {
                        reserves.add(candidate);
                        temporaryReserves = reserves;
                        temporaryReserve = candidate;
                    }
                }
            }
        } catch (Throwable t) {
            warn(t);
        }
    }

    private boolean isRetreat(Object order) throws Throwable {
        if (order == null) return false;
        if (order == retreatOrder) return true;
        Object kind = GameDiscovery.orderKind(cls(ORDER)).invoke(order);
        return kind instanceof Enum && "RETREAT".equals(((Enum<?>) kind).name());
    }

    private Object findReserveCandidate(Object player, Object enemy) throws Throwable {
        for (Object fm : new Object[]{player, enemy}) {
            for (String name : new String[]{"getAllEverDeployed", "getDeployed"}) {
                Object values = get(fm, FLEET, name, name.equals("getDeployed") ? Set.class : List.class);
                if (values instanceof Collection) {
                    for (Object d : (Collection) values) {
                        if (d instanceof DeployedFleetMemberAPI) {
                            Object m = ((DeployedFleetMemberAPI) d).getMember();
                            if (m != null) return m;
                        }
                    }
                }
            }
            for (String name : new String[]{"getRetreated", "getDestroyed", "getReserves"}) {
                Object values = get(fm, FLEET, name, Set.class);
                if (values instanceof Collection) {
                    for (Object m : (Collection) values) if (m != null) return m;
                }
            }
        }
        return null;
    }

    private void removeTemporaryReserve() {
        if (temporaryReserves != null && temporaryReserve != null) temporaryReserves.remove(temporaryReserve);
        temporaryReserves = null;
        temporaryReserve = null;
    }

    private void restoreOrder(Object d, Object previous) {
        if (orders == null) return;
        if (orders.get(d) != retreatOrder) return; // another system replaced this order
        if (previous == ABSENT) orders.remove(d);
        else orders.put(d, previous);
    }

    void restore(CombatEngineAPI e, boolean keepEnemyRetreat) {
        removeTemporaryReserve();
        if (!mirrored) return;
        try {
            if (!keepEnemyRetreat) {
                for (Map.Entry<Object, Object> entry : previousOrders.entrySet()) {
                    restoreOrder(entry.getKey(), entry.getValue());
                }
                if (appliedFullRetreat && tasks != null) {
                    write(tasks, TASKS, RETREAT_FIELD, boolean.class, Boolean.valueOf(previousFullRetreat));
                }
            }
        } catch (Throwable t) {
            warn(t);
        } finally {
            previousOrders.clear();
            mirrored = false;
            appliedFullRetreat = false;
            tasks = null;
            orders = null;
            retreatOrder = null;
        }
    }

    void clientTick(LiveCombatController c, LiveCombatController.Sender out, CombatEngineAPI e) {
        if (c.isPvp()) return;
        long ep = c.getBattleEpoch();
        if (clientEpoch != -1L && clientEpoch != ep && !c.isAuthority()) c.resendPendingClaim(out);
        clientEpoch = ep;
        if (c.consumeClaimRejected()) message(e, "Multiplayer: Victory cannot be claimed because the enemy is no longer in full retreat.");
    }

    private static void message(CombatEngineAPI e, String text) {
        try {
            if (e != null && e.getCombatUI() != null) e.getCombatUI().addMessage(0, text);
        } catch (RuntimeException ex) {
            log.warn("Multiplayer: could not display Claim Victory message", ex);
        }
    }

    private final class Hook {
        final Object original;
        final CombatEngineAPI engine;
        final LiveCombatController controller;
        final String battle;
        LiveCombatController.Sender sender;
        Object adapter;

        Hook(Object original, CombatEngineAPI engine, LiveCombatController controller, LiveCombatController.Sender sender) {
            this.original = original;
            this.engine = engine;
            this.controller = controller;
            this.sender = sender;
            this.battle = controller.getBattleId();
        }
    }

    public static void dispatch(Object hook, Object dialog, int option) {
        ClaimVictorySync self = ((HookRef) hook).owner;
        self.onDismissed(((HookRef) hook).hook, dialog, option);
    }

    private static final class HookRef {
        final ClaimVictorySync owner;
        final Hook hook;
        HookRef(ClaimVictorySync owner, Hook hook) { this.owner = owner; this.hook = hook; }
    }

    private void forward(Object original, Object dialog, int option) throws Throwable {
        genericCall(original, DELEGATE, "dialogDismissed", void.class,
                new Class<?>[]{cls(DIALOG), int.class}, dialog, Integer.valueOf(option));
    }

    private void onDismissed(Hook h, Object dialog, int option) {
        try {
            LiveCombatController c = h.controller;
            Object mode = get(dialog, ESCAPE, "getMode", cls(ESCAPE + "$Oo"));
            String name = mode instanceof Enum ? ((Enum<?>) mode).name() : "";
            boolean victory = "CAMPAIGN_VICTORY".equals(name) || "MISSION_VICTORY".equals(name);
            boolean current = h.battle != null && h.battle.equals(c.getBattleId());
            if (option != 0 || !victory || c.isPvp() || !current || c.partnerLeft()) {
                forward(h.original, dialog, option);
                return;
            }
            if (finished || authorityClaimSent) {
                forward(h.original, dialog, 1);
                return;
            }
            if (c.isAuthority()) {
                if (!c.isInLiveBattle()) {
                    forward(h.original, dialog, option);
                    return;
                }
                CombatProtocol.Aftermath af = aftermathSource != null ? aftermathSource.capture() : new CombatProtocol.Aftermath();
                removeTemporaryReserve();
                forward(h.original, dialog, option);
                finished = true;
                c.setClaimProcessingFrom(c.claimLocalPeer());
                if (c.markAuthorityClaimEnded()) {
                    authorityClaimSent = true;
                    if (h.sender != null) {
                        h.sender.send(c.attributedClaimEnd(af));
                    }
                }
                return;
            }
            if (!c.isInLiveBattle()) {
                forward(h.original, dialog, 1);
                return;
            }
            // Close the local dialog as a cancellation, then wait for the authority's CB_END.
            forward(h.original, dialog, 1);
            if (c.requestClaimVictory(h.sender)) {
                message(h.engine, "Multiplayer: Waiting for the battle authority to confirm Claim Victory...");
            }
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Throwable t) {
            throw new RuntimeException("Multiplayer: Claim Victory dialog failed", t);
        }
    }

    public void hookDialogs(CombatEngineAPI e, LiveCombatController c, LiveCombatController.Sender out) {
        if (!vanilla(e) || c == null || c.isPvp() || !c.isInLiveBattle() || c.partnerLeft()) return;
        try {
            bind(e);
            // 0.98.5a-RC10: use the public CombatEngineAPI.getCombatUI() instead of reflecting on
            // the obfuscated return type com.fs.starfarer.combat.K (which is renamed across RC builds).
            Object state = e.getCombatUI();
            if (state == null || !cls(STATE).isInstance(state)) return;
            Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
            scan(get(state, STATE, "getWidgetPanel", cls(PANEL)), state, e, c, out, seen, 0);
            scan(get(state, STATE, "getScreenPanel", cls(PANEL)), state, e, c, out, seen, 0);
            for (Iterator<Map.Entry<Object, Hook>> it = hooks.entrySet().iterator(); it.hasNext();) {
                if (!seen.contains(it.next().getKey())) it.remove();
            }
        } catch (Throwable t) {
            warn(t);
        }
    }

    private boolean isCombatMenu(Object node) {
        Class<?> known = discovered.get(ESCAPE);
        if (known != null) return known.isInstance(node);
        for (Class<?> k = node.getClass(); k != null; k = k.getSuperclass()) {
            if (GameDiscovery.isCombatMenu(k)) {
                discovered.put(ESCAPE, k);
                return true;
            }
        }
        return false;
    }

    private void scan(Object node, Object state, CombatEngineAPI e, LiveCombatController c,
                      LiveCombatController.Sender out, Set<Object> seen, int depth) throws Throwable {
        if (node == null || depth > 12 || seen.size() > 2000 || !seen.add(node)) return;
        if (isCombatMenu(node)) {
            Hook existing = hooks.get(node);
            if (existing != null) {
                existing.sender = out;
            } else {
                Object mode = get(node, ESCAPE, "getMode", cls(ESCAPE + "$Oo"));
                String name = mode instanceof Enum ? ((Enum<?>) mode).name() : "";
                Object delegate = get(node, DIALOG, "getDelegate", cls(DELEGATE));
                if (delegate == state && ("CAMPAIGN_VICTORY".equals(name) || "MISSION_VICTORY".equals(name))) {
                    Hook h = new Hook(delegate, e, c, out);
                    if (delegateFactory == null) {
                        MethodHandles.Lookup l = MethodHandles.lookup();
                        MethodType sam = MethodType.methodType(void.class, cls(DIALOG), int.class);
                        MethodHandle impl = l.findStatic(ClaimVictorySync.class, "dispatch",
                                MethodType.methodType(void.class, Object.class, Object.class, int.class));
                        CallSite cs = LambdaMetafactory.metafactory(l, "dialogDismissed",
                                MethodType.methodType(cls(DELEGATE), Object.class), sam, impl, sam);
                        delegateFactory = cs.getTarget().asType(MethodType.methodType(Object.class, Object.class));
                    }
                    Object ref = new HookRef(this, h);
                    h.adapter = delegateFactory.invokeExact(ref);
                    genericCall(node, DIALOG, "setDelegate", void.class, new Class<?>[]{cls(DELEGATE)}, h.adapter);
                    hooks.put(node, h);
                }
            }
        }
        if (cls(PANEL).isInstance(node)) {
            Object children = get(node, PANEL, "getChildrenCopy", List.class);
            if (children instanceof Collection) {
                for (Object child : (Collection) children) scan(child, state, e, c, out, seen, depth + 1);
            }
        }
    }

    void unhookDialogs() {
        try {
            for (Map.Entry<Object, Hook> entry : hooks.entrySet()) {
                Object d = entry.getKey();
                Hook h = entry.getValue();
                if (get(d, DIALOG, "getDelegate", cls(DELEGATE)) == h.adapter) {
                    genericCall(d, DIALOG, "setDelegate", void.class, new Class<?>[]{cls(DELEGATE)}, h.original);
                }
            }
        } catch (Throwable t) {
            warn(t);
        }
        hooks.clear();
    }

    public boolean processAuthorityRequest(CombatEngineAPI e, LiveCombatController c,
                                           LiveCombatController.Sender out, CombatProtocol.Aftermath af) {
        if (e == null || c == null || c.isPvp() || !c.isAuthority()) return false;
        String from = c.takeClaimRequest();
        if (from == null || authorityClaimSent || finished || !c.isInLiveBattle()) {
            c.setClaimProcessingFrom(null);
            return false;
        }
        if (e.isCombatOver() || !e.isEnemyInFullRetreat()) {
            c.rejectAcceptedClaim(from, out);
            return false;
        }
        removeTemporaryReserve();
        if (!finishClaimed(e)) {
            c.rejectAcceptedClaim(from, out);
            return false;
        }
        if (!c.markAuthorityClaimEnded()) return false;
        authorityClaimSent = true;
        if (out != null) {
            out.send(c.attributedClaimEnd(af));
        }
        return true;
    }

    public boolean finishClaimed(CombatEngineAPI e) {
        if (!vanilla(e)) return false;
        if (finished) return true;
        try {
            bind(e);
            Object state = e.getCombatUI();
            if (state == null || !cls(STATE).isInstance(state)) return false;
            removeTemporaryReserve();
            // Close any open Escape menu without executing its action before returning.
            for (Map.Entry<Object, Hook> entry : new ArrayList<Map.Entry<Object, Hook>>(hooks.entrySet())) {
                Object dialogType = read(state, STATE, "dialogType", cls(STATE + "$o"));
                if (dialogType != null) forward(entry.getValue().original, entry.getKey(), 1);
            }
            e.setDoNotEndCombat(false);
            genericCall(e, ENGINE, "setSideWithShipsDeployed", void.class, new Class<?>[]{int.class}, Integer.valueOf(0));
            String returnTo = (String) get(e, ENGINE, "getStateToReturnTo", String.class);
            if ("Campaign State".equals(returnTo)) write(state, STATE, "claimedVictory", boolean.class, Boolean.TRUE);
            genericCall(state, STATE, "endCombatAndShowDialogIfMission", void.class,
                    new Class<?>[]{cls(DIALOG)}, new Object[]{null});
            finished = true;
            return true;
        } catch (Throwable t) {
            warn(t);
            return false;
        }
    }

    /** Prevents CombatState from opening the initial deployment dialog (e.g. for read-only spectators). */
    public boolean suppressDeploymentDialog(CombatEngineAPI e) {
        if (!vanilla(e)) return false;
        try {
            bind(e);
            genericCall(e, ENGINE, "setShowDeploymentDialog", void.class,
                    new Class<?>[]{boolean.class}, Boolean.FALSE);
            return true;
        } catch (Throwable t) {
            warn(t);
            return false;
        }
    }

    /**
     * Pure: native dismiss option for a vanilla combat dialog on a read-only spectator, or -1 to leave it alone.
     * FULL_RETREAT is cancelled whenever it shows. The other dialogs are closed only once the battle has ended,
     * so the spectator can return to the campaign (vanilla returns only when dialogType == null).
     * DEPLOY stays with the existing deployment-dialog dismissal; SETTINGS and COMBAT_RESULTS are left alone.
     */
    public static int spectatorDialogDismissOption(String dialogTypeName, boolean battleEnded) {
        if (dialogTypeName == null) return -1;
        if ("FULL_RETREAT".equals(dialogTypeName)) return 1; // Cancel
        if (!battleEnded) return -1;
        switch (dialogTypeName) {
            case "RETREAT":
            case "SEARCH_AND_DESTROY":
                return 1; // No
            case "INFO":
            case "STANDING_ORDERS":
                return 0; // Ok
            case "COMBAT_MENU":
                return 1; // Dismiss
            case "CODEX":
                return 1; // Close
            default:
                return -1;
        }
    }

    /**
     * Spectator only: closes the open vanilla combat dialog chosen by {@link #spectatorDialogDismissOption}
     * through its native dismiss(int), the same way its Cancel/Dismiss/Ok button does.
     * Returns the closed dialog type name, or null when nothing was closed.
     */
    public String dismissSpectatorDialog(CombatEngineAPI e, boolean battleEnded) {
        if (!vanilla(e)) return null;
        try {
            bind(e);
            Object state = e.getCombatUI();
            if (state == null || !cls(STATE).isInstance(state)) return null;
            Object type = read(state, STATE, "dialogType", cls(STATE + "$o"));
            if (!(type instanceof Enum)) return null;
            String name = ((Enum<?>) type).name();
            int option = spectatorDialogDismissOption(name, battleEnded);
            if (option < 0) return null;
            Object dialog = findSpectatorDialog(get(state, STATE, "getWidgetPanel", cls(PANEL)), state, name, 0,
                    Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()));
            if (dialog == null) return null;
            Class<?> base = GameDiscovery.dialogBase(dialog.getClass());
            if (base == null) return null;
            MethodHandles.privateLookupIn(base, MethodHandles.lookup())
                    .findVirtual(base, "dismiss", MethodType.methodType(void.class, int.class))
                    .invoke(dialog, option);
            Object after = read(state, STATE, "dialogType", cls(STATE + "$o"));
            return after == type ? null : name;
        } catch (Throwable t) {
            warn(t);
            return null;
        }
    }

    private Object findSpectatorDialog(Object node, Object state, String typeName, int depth, Set<Object> seen)
            throws Throwable {
        if (node == null || depth > 12 || seen.size() > 2000 || !seen.add(node)) return null;
        if (GameDiscovery.dialogBase(node.getClass()) != null) {
            Object delegate = get(node, DIALOG, "getDelegate", cls(DELEGATE));
            boolean owned = delegate == state;
            if (!owned && "COMBAT_MENU".equals(typeName)) {
                // The Claim Victory hook may have wrapped the combat menu delegate.
                for (Hook h : hooks.values()) if (delegate == h.adapter) owned = true;
                owned = owned || isCombatMenu(node);
            }
            if (owned && dialogMatchesType(node, typeName)) return node;
        }
        if (cls(PANEL).isInstance(node)) {
            Object children = get(node, PANEL, "getChildrenCopy", List.class);
            if (children instanceof Collection) {
                for (Object child : (Collection) children) {
                    Object found = findSpectatorDialog(child, state, typeName, depth + 1, seen);
                    if (found != null) return found;
                }
            }
        }
        return null;
    }

    private boolean dialogMatchesType(Object node, String typeName) {
        boolean menu = isCombatMenu(node);
        if ("COMBAT_MENU".equals(typeName)) return menu;
        if (menu) return false;
        boolean deploy = false;
        Class<?> fdd = discovered.get(DEPLOY_DIALOG);
        if (fdd != null) deploy = fdd.isInstance(node);
        if (deploy) return false;
        boolean codex = node instanceof com.fs.starfarer.api.impl.codex.CodexDialogAPI;
        if ("CODEX".equals(typeName)) return codex;
        if (codex) return false;
        // FULL_RETREAT, RETREAT, SEARCH_AND_DESTROY and INFO are plain confirmation dialogs;
        // STANDING_ORDERS is its own dialog. Only one vanilla combat dialog is open at a time.
        return GameDiscovery.isDialogImplementation(node.getClass())
                || "STANDING_ORDERS".equals(typeName);
    }

    /** Dismisses an open vanilla fleet deployment dialog natively the same way Cancel does (dismiss(0)). */
    public boolean dismissDeploymentDialog(CombatEngineAPI e) {
        if (!vanilla(e)) return false;
        try {
            bind(e);
            Object state = e.getCombatUI();
            if (state == null || !cls(STATE).isInstance(state)) return false;
            Object fdd = read(state, STATE, "fdd", cls(DEPLOY_DIALOG));
            if (fdd == null) return false;
            genericCall(fdd, DEPLOY_DIALOG, "dismiss", void.class,
                    new Class<?>[]{int.class}, Integer.valueOf(0));
            return true;
        } catch (Throwable t) {
            warn(t);
            return false;
        }
    }

    static boolean isClaimedEnd(com.makethefuture.multiplayer.net.MultiplayerMessage m) {
        return m != null && m.getBool("claimedVictory", false);
    }
}
