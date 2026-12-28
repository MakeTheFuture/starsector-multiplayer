package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.InteractionDialogAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.campaign.rules.ExpressionAPI;
import com.fs.starfarer.api.campaign.rules.MemoryAPI;
import com.fs.starfarer.api.campaign.rules.RuleAPI;
import com.fs.starfarer.api.impl.campaign.rulecmd.BaseCommandPlugin;
import com.fs.starfarer.api.loading.AbilitySpecAPI;
import com.fs.starfarer.api.util.Misc;

/**
 * Installs checks into vanilla dialogue rules. A check runs before the first command of a rule,
 * so a blocked rule cannot change story flags, and hub offers are filtered as soon as they are created.
 */
public final class StoryMissionCommands extends BaseCommandPlugin {
    private static final Logger log = Global.getLogger(StoryMissionCommands.class);
    private static final String ADD_ABILITY = "com.fs.starfarer.api.impl.campaign.rulecmd.AddAbility";
    private static final long RESCAN_MS = 5000L;

    private static Bridge bridge;
    private static boolean unavailable;
    private static MultiplayerSession installedFor;
    private static boolean installedGuard;
    private static long lastScan;
    private static final List<GuardedScript> installed = new ArrayList<GuardedScript>();
    private static final ThreadLocal<Run> CURRENT = new ThreadLocal<Run>();

    public StoryMissionCommands() {}

    @Override
    public boolean execute(String ruleId, InteractionDialogAPI dialog, List<Misc.Token> params,
                           Map<String, MemoryAPI> memoryMap) {
        Run run = CURRENT.get();
        if (run == null || run.marker == null) return true;
        Marker marker = run.marker;
        run.marker = null;
        if (marker.index < 0) {
            if (!StoryMissionGuard.beforeRule(run.script.classes, run.script.params, dialog, memoryMap)) {
                run.blocked = true;
            }
        } else {
            int i = marker.index;
            StoryMissionGuard.afterCommand(run.script.classes.get(i), run.script.params.get(i), dialog, memoryMap);
        }
        return true;
    }

    static void sync(MultiplayerSession session) {
        if (session == null || !session.isLinked()) {
            if (installedFor != null || !installed.isEmpty()) uninstall();
            return;
        }
        boolean guard = StoryMissionGuard.active();
        long now = System.currentTimeMillis();
        if (session == installedFor && guard == installedGuard && now - lastScan < RESCAN_MS) return;
        if (session != installedFor || guard != installedGuard) uninstall();
        installedFor = session;
        installedGuard = guard;
        lastScan = now;

        SectorAPI sector = Global.getSector();
        if (sector == null || sector.getRules() == null || unavailable) return;
        try {
            if (bridge == null) {
                ClassLoader loader = sector.getRules().getClass().getClassLoader();
                if (!hasRules(loader)) return;
                bridge = new Bridge(loader);
            }
            scan(guard);
        } catch (Throwable e) {
            if (e instanceof Error && !(e instanceof LinkageError)) throw (Error) e;
            unavailable = true;
            uninstall();
            log.error("Multiplayer: story-guard could not attach to dialogue rules", e);
        }
    }

    private static boolean hasRules(ClassLoader loader) throws Throwable {
        if (loader == null) loader = StoryMissionCommands.class.getClassLoader();
        Class<?> c = Class.forName("com.fs.starfarer.campaign.rules.Rules", false, loader);
        Object raw = MethodHandles.privateLookupIn(c, MethodHandles.lookup())
                .findStaticGetter(c, "ô00000", Map.class).invoke();
        if (!(raw instanceof Map)) return false;
        for (Object group : ((Map<?, ?>) raw).values()) {
            if (group instanceof Collection && !((Collection<?>) group).isEmpty()) return true;
        }
        return false;
    }

    private static void scan(boolean guard) throws Throwable {
        Object raw = bridge.rules.invoke();
        if (!(raw instanceof Map)) return;
        int added = 0;
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
        for (Object group : new ArrayList<Object>(((Map<?, ?>) raw).values())) {
            if (!(group instanceof Collection)) continue;
            for (Object item : new ArrayList<Object>((Collection<?>) group)) {
                if (!(item instanceof RuleAPI) || !seen.add(item)) continue;
                Object scriptObj = bridge.getScript.invoke(item);
                if (!(scriptObj instanceof List) || scriptObj instanceof GuardedScript) continue;
                @SuppressWarnings("unchecked")
                List<Object> script = (List<Object>) scriptObj;
                List<String> classes = new ArrayList<String>();
                List<List<Misc.Token>> params = new ArrayList<List<Misc.Token>>();
                boolean relevant = false;
                String template = null;
                for (Object expression : script) {
                    String c = "";
                    List<Misc.Token> p = new ArrayList<Misc.Token>();
                    if (expression != null && bridge.expressionClass.isInstance(expression)) {
                        Object command = bridge.commandClass.invoke(expression);
                        Object args = bridge.commandParams.invoke(expression);
                        if (command instanceof String) c = (String) command;
                        if (args instanceof List) {
                            for (Object t : (List<?>) args) if (t instanceof Misc.Token) p.add((Misc.Token) t);
                        }
                    }
                    classes.add(c);
                    params.add(p);
                    if (StoryMissionGuard.isRelevant(c)) {
                        relevant = true;
                        if (template == null) {
                            Object text = bridge.expressionText.invoke(expression);
                            if (text instanceof String && !((String) text).trim().startsWith("!")) {
                                template = (String) text;
                            }
                        }
                    }
                    if (ADD_ABILITY.equals(c) && !p.isEmpty() && !p.get(0).isVariable()) {
                        discoverModdedAbility(p.get(0).string);
                    }
                }
                if (!guard || !relevant) continue;
                if (template == null) template = "AcceptMission";
                GuardedScript wrapped = new GuardedScript(item, script, classes, params);
                wrapped.prepare(template);
                bridge.setScript.invoke(item, wrapped);
                installed.add(wrapped);
                added++;
            }
        }
        if (added > 0) log.info("Multiplayer: story-guard attached rules=" + added);
    }

    private static void discoverModdedAbility(String id) {
        if (id == null || id.isEmpty() || Global.getSettings() == null) return;
        try {
            AbilitySpecAPI spec = Global.getSettings().getAbilitySpec(id);
            if (spec != null && spec.getSourceMod() != null) StoryUnlockSync.discoverAbility(id);
        } catch (RuntimeException e) {
            log.warn("Multiplayer: could not inspect dialogue ability=" + MissionScopeClassifier.clean(id));
        }
    }

    private static void uninstall() {
        for (GuardedScript g : installed) {
            try {
                Object current = bridge.getScript.invoke(g.rule);
                if (current == g) bridge.setScript.invoke(g.rule, g.original);
            } catch (Throwable e) {
                if (e instanceof Error && !(e instanceof LinkageError)) throw (Error) e;
                log.warn("Multiplayer: story-guard could not restore a dialogue rule", e);
            }
            g.removed = true;
        }
        installed.clear();
        installedFor = null;
        installedGuard = false;
        CURRENT.remove();
    }

    private static final class Marker {
        final int index;
        Marker(int index) { this.index = index; }
    }

    private static final class GuardedScript extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;
        final transient Object rule;
        final transient List<Object> original;
        final transient List<String> classes;
        final transient List<List<Misc.Token>> params;
        transient List<Object> execution;
        transient Map<Object, Marker> markers;
        transient boolean removed;

        GuardedScript(Object rule, List<Object> original, List<String> classes, List<List<Misc.Token>> params) {
            super(original);
            this.rule = rule;
            this.original = original;
            this.classes = classes;
            this.params = params;
        }

        void prepare(String template) throws Throwable {
            execution = new ArrayList<Object>();
            markers = new IdentityHashMap<Object, Marker>();
            addMarker(-1, template);
            for (int i = 0; i < size(); i++) {
                execution.add(get(i));
                if (StoryMissionGuard.isCall(classes.get(i))) addMarker(i, template);
            }
        }

        private void addMarker(int index, String template) throws Throwable {
            Object marker = bridge.newExpression.invoke(template);
            bridge.setCommandClass.invoke(marker, StoryMissionCommands.class.getName());
            markers.put(marker, new Marker(index));
            execution.add(marker);
        }

        @Override
        public Iterator<Object> iterator() {
            if (removed || execution == null || !StoryMissionGuard.active()) return super.iterator();
            return new Run(this);
        }
    }

    private static final class Run implements Iterator<Object> {
        final GuardedScript script;
        int next;
        boolean blocked;
        Marker marker;

        Run(GuardedScript script) { this.script = script; }

        @Override
        public boolean hasNext() {
            boolean more = !blocked && next < script.execution.size();
            if (!more && CURRENT.get() == this) CURRENT.remove();
            return more;
        }

        @Override
        public Object next() {
            if (!hasNext()) throw new java.util.NoSuchElementException();
            Object value = script.execution.get(next++);
            Marker m = script.markers.get(value);
            if (m != null) {
                marker = m;
                CURRENT.set(this);
            }
            return value;
        }
    }

    /** Access to the Starsector 0.98.5a-RC10 rule engine, which has no public API for listing rules. */
    private static final class Bridge {
        final Class<?> expressionClass;
        final MethodHandle rules, getScript, setScript, commandClass, commandParams, expressionText;
        final MethodHandle newExpression, setCommandClass;

        Bridge(ClassLoader loader) throws ReflectiveOperationException {
            if (loader == null) loader = StoryMissionCommands.class.getClassLoader();
            Class<?> rulesClass = Class.forName("com.fs.starfarer.campaign.rules.Rules", false, loader);
            expressionClass = Class.forName("com.fs.starfarer.campaign.rules.oOOO", false, loader);
            if (!ExpressionAPI.class.isAssignableFrom(expressionClass)) {
                throw new NoSuchMethodException("Unexpected dialogue expression class");
            }
            MethodHandles.Lookup rl = MethodHandles.privateLookupIn(rulesClass, MethodHandles.lookup());
            rules = rl.findStaticGetter(rulesClass, "ô00000", Map.class);

            Class<?> ruleClass = findRuleClass(loader);
            MethodHandles.Lookup ruleLookup = MethodHandles.privateLookupIn(ruleClass, MethodHandles.lookup());
            getScript = MethodHandles.publicLookup().findVirtual(ruleClass, "getScript", MethodType.methodType(List.class));
            setScript = ruleLookup.findSetter(ruleClass, "Ò00000", List.class);

            MethodHandles.Lookup pub = MethodHandles.publicLookup();
            commandClass = pub.findVirtual(expressionClass, "getCommandClass", MethodType.methodType(String.class));
            commandParams = pub.findVirtual(expressionClass, "getCommandParams", MethodType.methodType(List.class));
            expressionText = pub.findVirtual(expressionClass, "getString", MethodType.methodType(String.class));
            newExpression = pub.findConstructor(expressionClass, MethodType.methodType(void.class, String.class));
            setCommandClass = MethodHandles.privateLookupIn(expressionClass, MethodHandles.lookup())
                    .findSetter(expressionClass, "Ø00000", String.class);
        }

        private static Class<?> findRuleClass(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> rulesClass = Class.forName("com.fs.starfarer.campaign.rules.Rules", false, loader);
            MethodHandles.Lookup rl = MethodHandles.privateLookupIn(rulesClass, MethodHandles.lookup());
            Object raw;
            try {
                raw = rl.findStaticGetter(rulesClass, "ô00000", Map.class).invoke();
            } catch (Throwable e) {
                if (e instanceof Error && !(e instanceof LinkageError)) throw (Error) e;
                throw new IllegalStateException("Could not read dialogue rules", e);
            }
            if (raw instanceof Map) {
                for (Object group : ((Map<?, ?>) raw).values()) {
                    if (!(group instanceof Collection)) continue;
                    for (Object item : (Collection<?>) group) {
                        if (item instanceof RuleAPI) return item.getClass();
                    }
                }
            }
            throw new ClassNotFoundException("No dialogue rules are loaded");
        }
    }
}
