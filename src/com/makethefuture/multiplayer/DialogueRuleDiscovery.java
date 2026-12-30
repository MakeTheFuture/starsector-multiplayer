package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fs.starfarer.api.campaign.rules.ExpressionAPI;
import com.fs.starfarer.api.campaign.rules.RuleAPI;

/** Discovers the dialogue rule engine from the live sector's rules object. */
final class DialogueRuleDiscovery {
    final Class<?> expressionClass;
    final MethodHandle rules, getScript, setScript, commandClass, commandParams, expressionText;
    final MethodHandle newExpression, setCommandClass;

    private DialogueRuleDiscovery(ClassLoader loader, MethodHandle rules, Class<?> ruleClass) throws Throwable {
        this.rules = rules;
        GameClassMetadata.Member script = GameClassMetadata.backingField(ruleClass, "getScript", List.class);
        getScript = GameClassMetadata.virtual(ruleClass, "getScript", List.class);
        setScript = GameClassMetadata.setter(loader, script, List.class);

        Class<?> expression = null;
        Object raw = rules.invoke();
        if (raw instanceof Map) {
            outer:
            for (Object group : new ArrayList<Object>(((Map<?, ?>) raw).values())) {
                if (!(group instanceof Collection)) continue;
                for (Object item : new ArrayList<Object>((Collection<?>) group)) {
                    if (!(item instanceof RuleAPI)) continue;
                    if (item.getClass() == ruleClass) {
                        expression = fromList(getScript.invoke(item));
                        if (expression != null) break outer;
                    }
                }
            }
        }
        if (expression == null) {
            Matcher m = Pattern.compile("<L([^;<>]+);>").matcher(script.signature);
            if (m.find()) {
                String name = m.group(1).replace('/', '.');
                Class<?> candidate = GameClassMetadata.load(loader, name);
                if (isExpression(candidate)) expression = candidate;
            }
        }
        if (expression == null && raw instanceof Map) {
            // Conditions use the same expression implementation when every script is empty.
            outerConditions:
            for (Object group : new ArrayList<Object>(((Map<?, ?>) raw).values())) {
                if (!(group instanceof Collection)) continue;
                for (Object item : new ArrayList<Object>((Collection<?>) group)) {
                    if (item == null || item.getClass() != ruleClass) continue;
                    GameClassMetadata meta = GameClassMetadata.of(ruleClass);
                    if (meta == null) continue;
                    for (GameClassMetadata.Member f : meta.fields) {
                        if (f.isStatic() || !f.desc.equals("Ljava/util/List;")) continue;
                        expression = fromList(GameClassMetadata.getter(loader, f, List.class).invoke(item));
                        if (expression != null) break outerConditions;
                    }
                }
            }
        }
        if (expression == null) {
            throw new ClassNotFoundException("No compatible dialogue expression is loaded");
        }
        expressionClass = expression;
        commandClass = GameClassMetadata.virtual(expression, "getCommandClass", String.class);
        commandParams = GameClassMetadata.virtual(expression, "getCommandParams", List.class);
        expressionText = GameClassMetadata.virtual(expression, "getString", String.class);
        newExpression = MethodHandles.publicLookup().findConstructor(expression,
                MethodType.methodType(void.class, String.class));
        setCommandClass = GameClassMetadata.setter(loader,
                GameClassMetadata.backingField(expression, "getCommandClass", String.class), String.class);
    }

    static DialogueRuleDiscovery discover(Object liveRules) throws Throwable {
        if (liveRules == null) return null;
        ClassLoader loader = liveRules.getClass().getClassLoader();
        if (loader == null) loader = DialogueRuleDiscovery.class.getClassLoader();
        MethodHandle rules = findRules(liveRules, loader);
        if (rules == null) throw new NoSuchFieldException("Could not identify dialogue rule collection");
        Object raw = rules.invoke();
        Class<?> rule = firstRule(raw);
        if (rule == null) return null;
        return new DialogueRuleDiscovery(loader, rules, rule);
    }

    static boolean hasRules(Object raw) {
        if (!(raw instanceof Map)) return false;
        for (Object group : ((Map<?, ?>) raw).values()) {
            if (group instanceof Collection && !((Collection<?>) group).isEmpty()) return true;
        }
        return false;
    }

    private static Class<?> firstRule(Object raw) {
        if (raw instanceof Map) {
            for (Object group : ((Map<?, ?>) raw).values()) {
                if (!(group instanceof Collection)) continue;
                for (Object item : (Collection<?>) group) {
                    if (item instanceof RuleAPI) return item.getClass();
                }
            }
        }
        return null;
    }

    private static Class<?> fromList(Object value) {
        if (value instanceof List) {
            for (Object item : (List<?>) value) {
                if (item != null && isExpression(item.getClass())) return item.getClass();
            }
        }
        return null;
    }

    static boolean isExpression(Class<?> c) {
        if (c == null || !ExpressionAPI.class.isAssignableFrom(c) || c.isInterface()) return false;
        GameClassMetadata meta = GameClassMetadata.of(c);
        if (meta == null || !((meta.access & 1) != 0) || (meta.access & 0x0400) != 0) return false;
        GameClassMetadata.Member ctor = meta.method("<init>", "(Ljava/lang/String;)V");
        if (ctor == null || !ctor.isPublic()) return false;
        try {
            GameClassMetadata.virtual(c, "getCommandClass", String.class);
            GameClassMetadata.virtual(c, "getCommandParams", List.class);
            GameClassMetadata.virtual(c, "getString", String.class);
            GameClassMetadata.backingField(c, "getCommandClass", String.class);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return false;
        }
    }

    private static MethodHandle findRules(Object liveRules, ClassLoader loader) throws Throwable {
        Class<?> live = liveRules.getClass();
        List<Class<?>> candidates = new ArrayList<Class<?>>();
        Set<String> seen = new HashSet<String>();
        candidates.add(live);
        seen.add(live.getName());
        for (Class<?> c = live; c != null && c.getName().startsWith("com.fs."); c = c.getSuperclass()) {
            if (seen.add(c.getName())) candidates.add(c);
            GameClassMetadata meta = GameClassMetadata.of(c);
            if (meta == null) continue;
            for (GameClassMetadata.Member m : meta.methods) {
                if (!m.name.equals("getAllMatching") && !m.name.equals("getBestMatching")) continue;
                for (GameClassMetadata.Ref r : meta.refs(m)) {
                    if (!r.owner.startsWith("com.fs.") || r.owner.startsWith("com.fs.starfarer.api.")) continue;
                    if (seen.add(r.owner)) candidates.add(GameClassMetadata.load(loader, r.owner));
                }
            }
        }
        MethodHandle found = null;
        MethodHandle empty = null;
        for (Class<?> c : candidates) {
            GameClassMetadata meta = GameClassMetadata.of(c);
            if (meta == null) continue;
            for (GameClassMetadata.Member f : meta.fields) {
                if (!f.isStatic() || !f.desc.equals("Ljava/util/Map;")) continue;
                boolean collection = f.signature.isEmpty()
                        || f.signature.matches(".*Ljava/util/(Collection|Set|LinkedHashSet|HashSet|List|ArrayList)<.*");
                if (!collection) continue;
                MethodHandle h = GameClassMetadata.getter(loader, f, Map.class);
                Object value = h.invoke();
                if (firstRule(value) != null) {
                    if (found != null) throw new NoSuchFieldException("Ambiguous dialogue rule collection");
                    found = h;
                } else if (empty == null && !f.signature.isEmpty() && isRuleCollection(f.signature, loader)) {
                    empty = h;
                }
            }
        }
        return found != null ? found : empty;
    }

    private static boolean isRuleCollection(String signature, ClassLoader loader) {
        Matcher m = Pattern.compile("L([^;<]+);").matcher(signature);
        while (m.find()) {
            String name = m.group(1).replace('/', '.');
            if (!name.startsWith("com.fs.")) continue;
            try {
                if (RuleAPI.class.isAssignableFrom(GameClassMetadata.load(loader, name))) return true;
            } catch (ClassNotFoundException | LinkageError e) {
                return false;
            }
        }
        return false;
    }
}
