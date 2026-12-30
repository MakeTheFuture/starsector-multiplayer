package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;

import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.StoryPointActionDelegate;

/** Structural discovery for game classes and members whose names differ between platforms. */
final class GameDiscovery {
    private GameDiscovery() {}

    static Class<?> load(ClassLoader loader, String name) throws ClassNotFoundException {
        return GameClassMetadata.load(loader, name);
    }

    private static GameClassMetadata require(Class<?> c) throws ClassNotFoundException {
        GameClassMetadata m = GameClassMetadata.of(c);
        if (m == null) throw new ClassNotFoundException("No class metadata for " + (c == null ? "null" : c.getName()));
        return m;
    }

    static MethodHandle savesDirectory(Class<?> settings) throws ReflectiveOperationException {
        GameClassMetadata meta = require(settings);
        List<GameClassMetadata.Member> found = new ArrayList<GameClassMetadata.Member>();
        for (GameClassMetadata.Member m : meta.methods) {
            if (m.isStatic() && m.isPublic() && m.desc.equals("()Ljava/lang/String;")
                    && meta.usesString(m, "com.fs.starfarer.settings.paths.saves")) found.add(m);
        }
        GameClassMetadata.Member m = GameClassMetadata.unique(found, "save directory getter");
        return MethodHandles.publicLookup().findStatic(settings, m.name, MethodType.methodType(String.class));
    }

    static MethodHandle saveGame(Class<?> manager) throws ReflectiveOperationException {
        List<GameClassMetadata.Member> found = new ArrayList<GameClassMetadata.Member>();
        ClassLoader loader = manager.getClassLoader();
        for (GameClassMetadata.Member m : require(manager).methods) {
            if (!m.isStatic() || !m.isPublic()) continue;
            if (!m.desc.matches("\\(L[^;]+;JZ\\)Ljava/lang/String;")) continue;
            MethodType t = GameClassMetadata.methodType(loader, m.desc);
            if (CampaignUIAPI.class.isAssignableFrom(t.parameterType(0))) found.add(m);
        }
        GameClassMetadata.Member m = GameClassMetadata.unique(found, "campaign save method");
        return MethodHandles.publicLookup().findStatic(manager, m.name, GameClassMetadata.methodType(loader, m.desc));
    }

    static MethodHandle loadGame(Class<?> manager, Class<?>[] interfaces, boolean mostRecent)
            throws ReflectiveOperationException {
        List<GameClassMetadata.Member> found = new ArrayList<GameClassMetadata.Member>();
        ClassLoader loader = manager.getClassLoader();
        for (GameClassMetadata.Member m : require(manager).methods) {
            if (!m.isStatic() || !m.isPublic()) continue;
            String pattern = mostRecent
                    ? "\\(L[^;]+;L[^;]+;Z\\)Ljava/lang/String;"
                    : "\\(Ljava/lang/String;L[^;]+;L[^;]+;\\)Ljava/lang/String;";
            if (!m.desc.matches(pattern)) continue;
            MethodType t = GameClassMetadata.methodType(loader, m.desc);
            int first = mostRecent ? 0 : 1;
            Class<?> a = t.parameterType(first), b = t.parameterType(first + 1);
            if (a == b || !contains(interfaces, a) || !contains(interfaces, b)) continue;
            if (!CampaignUIAPI.class.isAssignableFrom(b)) continue;
            found.add(m);
        }
        if (found.isEmpty()) return null;
        GameClassMetadata.Member m = GameClassMetadata.unique(found, "campaign load method");
        return MethodHandles.publicLookup().findStatic(manager, m.name, GameClassMetadata.methodType(loader, m.desc));
    }

    private static boolean contains(Class<?>[] classes, Class<?> c) {
        for (Class<?> x : classes) if (x == c) return true;
        return false;
    }

    static GameClassMetadata.Member combatOrders(Class<?> tasks) throws ReflectiveOperationException {
        GameClassMetadata meta = require(tasks);
        GameClassMetadata.Member method = meta.method("getOrdersForFleetMember", null);
        if (method != null) {
            for (GameClassMetadata.Ref r : meta.refs(method)) {
                if (r.tag != 180 || !r.desc.equals("Ljava/util/Map;")) continue;
                GameClassMetadata.Member f = GameClassMetadata.field(tasks.getClassLoader(), r);
                if (f != null && !f.isStatic() && f.signature.startsWith("Ljava/util/Map<")) return f;
            }
        }
        throw new NoSuchFieldException("Could not identify combat orders");
    }

    static Class<?> combatOrderType(Class<?> tasks) throws ReflectiveOperationException {
        GameClassMetadata.Member m = GameClassMetadata.findMethod(tasks, "getOrdersForFleetMember", 1);
        if (m == null) throw new NoSuchMethodException("getOrdersForFleetMember");
        return GameClassMetadata.methodType(tasks.getClassLoader(), m.desc).returnType();
    }

    static Class<?> orderKindType(Class<?> order) throws ReflectiveOperationException {
        List<Class<?>> found = new ArrayList<Class<?>>();
        for (GameClassMetadata.Member m : require(order).methods) {
            if (!m.name.equals("<init>") || !m.desc.matches("\\(L[^;]+;Z\\)V")) continue;
            Class<?> c = GameClassMetadata.methodType(order.getClassLoader(), m.desc).parameterType(0);
            if (c.isEnum()) found.add(c);
        }
        return GameClassMetadata.unique(found, "combat order type");
    }

    static MethodHandle orderKind(Class<?> order) throws ReflectiveOperationException {
        Class<?> kind = orderKindType(order);
        List<GameClassMetadata.Member> found = new ArrayList<GameClassMetadata.Member>();
        for (GameClassMetadata.Member m : require(order).methods) {
            if (!m.isStatic() && m.desc.equals("()" + kind.descriptorString())) found.add(m);
        }
        return GameClassMetadata.bind(order, GameClassMetadata.unique(found, "combat order getter"));
    }

    static boolean isStickyMessageDisplay(Class<?> c) {
        return c != null && com.fs.starfarer.api.campaign.MessageDisplayAPI.class.isAssignableFrom(c)
                && hasMethods(c, "isSticky", "clearSticky");
    }

    static boolean isOfficerRow(Class<?> c) {
        return hasMethods(c, "getOfficerData", "showUnremovable", "activateDeactivateRequirementsMet",
                "updateStatusString");
    }

    static boolean isCargoGrid(Class<?> c) {
        return hasMethods(c, "updateFilteredCargo", "updateGridSize", "getCustomFilter", "setCargo",
                "getCargoDataView");
    }

    static boolean isAccidentDialog(Class<?> c) {
        GameClassMetadata meta = GameClassMetadata.of(c);
        if (meta == null || !c.getName().startsWith("com.fs.starfarer.campaign.accidents.")
                || c.getSuperclass() == null || !isDialogImplementation(c.getSuperclass())) return false;
        for (GameClassMetadata.Member ctor : meta.methods) {
            if (!ctor.name.equals("<init>") || GameClassMetadata.parameterCount(ctor.desc) != 3) continue;
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("L(com/fs/starfarer/campaign/accidents/[^;]+);\\)V$").matcher(ctor.desc);
            if (!m.find()) continue;
            GameClassMetadata data = GameClassMetadata.of(c.getClassLoader(), m.group(1).replace('/', '.'));
            if (data == null) continue;
            for (GameClassMetadata.Member d : data.methods) {
                if (d.name.equals("<init>") && d.desc.startsWith("(Lcom/fs/starfarer/campaign/accidents/AccidentRisk$")
                        && d.desc.endsWith(";Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V")) return true;
            }
        }
        return false;
    }

    static Class<?> dialogDelegate(Class<?> dialog) throws ReflectiveOperationException {
        return GameClassMetadata.returnType(dialog, "getDelegate");
    }

    static Class<?> dialogBase(Class<?> c) {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            GameClassMetadata m = GameClassMetadata.of(k);
            if (m != null && m.hasMethod("getDelegate") && m.hasMethod("setDelegate")
                    && m.hasMethod("setAbsorbOutsideEvents")) return k;
        }
        return null;
    }

    static Class<?> combatEscape(Class<?> state) throws ReflectiveOperationException {
        // CombatState implements the dialog callback interface; its parameter identifies the base dialog.
        for (Class<?> i : state.getInterfaces()) {
            GameClassMetadata m = GameClassMetadata.of(i);
            if (m == null) continue;
            for (GameClassMetadata.Member method : m.methods) {
                if (method.name.equals("dialogDismissed") && method.desc.matches("\\(L[^;]+;I\\)V")) {
                    return GameClassMetadata.methodType(state.getClassLoader(), method.desc).parameterType(0);
                }
            }
        }
        throw new ClassNotFoundException("Could not identify combat dialog base");
    }

    static boolean hasMethods(Class<?> c, String... names) {
        GameClassMetadata m = GameClassMetadata.of(c);
        if (m == null) return false;
        for (String n : names) if (!m.hasMethod(n)) return false;
        return true;
    }

    static boolean isCommDirectory(Class<?> c) {
        GameClassMetadata m = GameClassMetadata.of(c);
        if (m == null) return false;
        for (GameClassMetadata.Member ctor : m.methods) {
            if (ctor.name.equals("<init>")
                    && ctor.desc.startsWith("(Lcom/fs/starfarer/campaign/CommDirectory;Lcom/fs/starfarer/api/campaign/SectorEntityToken;")) {
                return true;
            }
        }
        return false;
    }

    static boolean isCommGrid(Class<?> c) {
        return hasMethods(c, "getItems", "getData", "getColumns", "getRows", "getVisiblityPad");
    }

    static boolean isDialogImplementation(Class<?> c) {
        return hasMethods(c, "setConfirmShortcut", "getInnerPanel", "dismiss");
    }

    static boolean isWarningDialog(Class<?> c) {
        return hasMethods(c, "doNotShowAgain", "showIfNeeded");
    }

    static boolean isRefitTab(Class<?> c) {
        return hasMethods(c, "getRefitPanel", "getButtonToMember", "showUnsavedChangesDialog");
    }

    static boolean isPersonPanel(Class<?> c) {
        return hasMethods(c, "getPerson", "isMinimalMode", "isWithRelBar", "setSecond", "hideRankNamePost");
    }

    /** Reads constructor assignments, whose parameter order is part of the option's structure. */
    static GameClassMetadata.Member optionField(Class<?> option, int argument) throws ReflectiveOperationException {
        GameClassMetadata meta = require(option);
        GameClassMetadata.Member ctor = meta.method("<init>",
                "(Ljava/lang/String;Ljava/lang/Object;Ljava/awt/Color;Ljava/lang/String;)V");
        if (ctor == null) throw new NoSuchMethodException("Could not identify dialogue option constructor");
        byte[] b = ctor.code;
        for (GameClassMetadata.Ref r : meta.refs(ctor)) {
            if (r.tag != 181 || !r.owner.equals(option.getName())) continue;
            int p = r.offset;
            int arg = -1;
            if (p >= 1 && (b[p - 1] & 255) >= 0x2a && (b[p - 1] & 255) <= 0x2d) {
                arg = (b[p - 1] & 255) - 0x2a;
            } else if (p >= 2 && (b[p - 2] & 255) == 0x19) {
                arg = b[p - 1] & 255;
            }
            if (arg == argument) {
                GameClassMetadata.Member f = GameClassMetadata.field(option.getClassLoader(), r);
                if (f != null) return f;
            }
        }
        throw new NoSuchFieldException("Could not identify dialogue option field " + argument);
    }

    static GameClassMetadata.Member uniqueField(Class<?> c, String desc) {
        GameClassMetadata meta = GameClassMetadata.of(c);
        if (meta == null) return null;
        GameClassMetadata.Member found = null;
        for (GameClassMetadata.Member f : meta.fields) {
            if (!f.isStatic() && f.desc.equals(desc)) {
                if (found != null) return null;
                found = f;
            }
        }
        return found;
    }

    static Object readField(Object object, GameClassMetadata.Member f) throws Throwable {
        if (f == null) throw new NoSuchFieldException("Could not identify game field");
        ClassLoader loader = object.getClass().getClassLoader();
        Class<?> type = GameClassMetadata.type(loader, f.desc);
        return GameClassMetadata.getter(loader, f, type).invoke(object);
    }

    static GameClassMetadata.Member optionConfirmation(Class<?> option) throws ReflectiveOperationException {
        ClassLoader loader = option.getClassLoader();
        int nested = option.getName().lastIndexOf('$');
        if (nested > 0) {
            GameClassMetadata outer = GameClassMetadata.of(loader, option.getName().substring(0, nested));
            if (outer != null) {
                GameClassMetadata.Member m = outer.method("addOptionConfirmation",
                        "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V");
                for (GameClassMetadata.Ref r : outer.refs(m)) {
                    if (r.tag == 181 && r.owner.equals(option.getName()) && r.desc.equals("Ljava/lang/String;")) {
                        GameClassMetadata.Member f = GameClassMetadata.field(loader, r);
                        if (f != null) return f;
                    }
                }
            }
        }
        throw new NoSuchFieldException("Could not identify dialogue option confirmation");
    }

    static StoryPointActionDelegate storyDelegate(Object item) throws Throwable {
        Class<?> c = item.getClass();
        String desc = StoryPointActionDelegate.class.descriptorString();
        GameClassMetadata.Member direct = uniqueField(c, desc);
        if (direct != null) {
            Object value = readField(item, direct);
            if (value instanceof StoryPointActionDelegate) return (StoryPointActionDelegate) value;
        }
        GameClassMetadata meta = GameClassMetadata.of(c);
        if (meta == null) return null;
        for (GameClassMetadata.Member f : meta.fields) {
            if (f.isStatic() || !f.desc.startsWith("Lcom/fs/") || f.desc.startsWith("Lcom/fs/starfarer/api/")) continue;
            GameClassMetadata nested = GameClassMetadata.of(c.getClassLoader(),
                    f.desc.substring(1, f.desc.length() - 1).replace('/', '.'));
            if (nested == null) continue;
            boolean hasDelegate = false;
            for (GameClassMetadata.Member nf : nested.fields) {
                if (!nf.isStatic() && nf.desc.equals(desc)) hasDelegate = true;
            }
            if (!hasDelegate) continue;
            Object wrapper = readField(item, f);
            if (wrapper != null) {
                Object value = readField(wrapper, uniqueField(wrapper.getClass(), desc));
                if (value instanceof StoryPointActionDelegate) return (StoryPointActionDelegate) value;
            }
        }
        return null;
    }

    static MethodHandle calledBy(Class<?> caller, String callerMethod, Class<?> target, String targetDesc)
            throws ReflectiveOperationException {
        List<GameClassMetadata.Member> found = new ArrayList<GameClassMetadata.Member>();
        GameClassMetadata tm = require(target);
        for (Class<?> k = caller; k != null; k = k.getSuperclass()) {
            GameClassMetadata cm = GameClassMetadata.of(k);
            if (cm == null) continue;
            for (GameClassMetadata.Member m : cm.methods) {
                if (!m.name.equals(callerMethod)) continue;
                for (GameClassMetadata.Ref r : cm.refs(m)) {
                    if (r.owner.equals(target.getName()) && r.desc.equals(targetDesc)) {
                        GameClassMetadata.Member t = tm.method(r.name, r.desc);
                        if (t != null && !found.contains(t)) found.add(t);
                    }
                }
            }
        }
        return GameClassMetadata.bind(target, GameClassMetadata.unique(found, "renderer method used by " + callerMethod));
    }

    static MethodHandle rendererText(Class<?> button, Class<?> text) throws ReflectiveOperationException {
        return calledBy(button, "getText", text, "()Ljava/lang/String;");
    }

    static MethodHandle textRenderer(Class<?> renderer) throws ReflectiveOperationException {
        List<GameClassMetadata.Member> found = new ArrayList<GameClassMetadata.Member>();
        for (GameClassMetadata.Member m : require(renderer).methods) {
            if (m.isStatic() || !m.desc.startsWith("()Lcom/fs/graphics/")) continue;
            GameClassMetadata target = GameClassMetadata.of(renderer.getClassLoader(),
                    m.desc.substring(3, m.desc.length() - 1).replace('/', '.'));
            if (target != null && isTextRenderer(target)) found.add(m);
        }
        return GameClassMetadata.bind(renderer, GameClassMetadata.unique(found, "text renderer"));
    }

    private static boolean isTextRenderer(GameClassMetadata m) {
        boolean mask = false, indices = false, colors = false;
        for (GameClassMetadata.Member method : m.methods) {
            mask |= method.desc.equals("([Z)V");
            indices |= method.desc.equals("([I)V");
            colors |= method.desc.equals("([Ljava/awt/Color;)V");
        }
        return mask && indices && colors;
    }

    static MethodHandle rendererMethod(Class<?> text, String desc) throws ReflectiveOperationException {
        List<GameClassMetadata.Member> found = new ArrayList<GameClassMetadata.Member>();
        for (GameClassMetadata.Member m : require(text).methods) {
            if (!m.isStatic() && m.isPublic() && m.desc.equals(desc)) found.add(m);
        }
        return GameClassMetadata.bind(text, GameClassMetadata.unique(found, "text renderer method " + desc));
    }

    static MethodHandle resetHighlights(Class<?> text) throws ReflectiveOperationException {
        GameClassMetadata meta = require(text);
        GameClassMetadata.Member mask = null;
        for (GameClassMetadata.Member m : meta.methods) {
            if (!m.isStatic() && m.desc.equals("([Z)V")) {
                List<GameClassMetadata.Ref> refs = meta.refs(m);
                if (refs.size() == 1 && refs.get(0).tag == 181) {
                    if (mask != null) throw new NoSuchMethodException("Ambiguous highlight mask setter");
                    mask = GameClassMetadata.field(text.getClassLoader(), refs.get(0));
                }
            }
        }
        List<GameClassMetadata.Member> found = new ArrayList<GameClassMetadata.Member>();
        if (mask != null) {
            for (GameClassMetadata.Member m : meta.methods) {
                if (m.isStatic() || !m.desc.equals("()V")) continue;
                List<GameClassMetadata.Ref> refs = meta.refs(m);
                int ints = 0;
                boolean clearsMask = false, writesOnly = true;
                for (GameClassMetadata.Ref r : refs) {
                    if (r.tag != 181) writesOnly = false;
                    if (r.desc.equals("I")) ints++;
                    if (r.name.equals(mask.name) && r.desc.equals(mask.desc)) clearsMask = true;
                }
                if (writesOnly && ints == 2 && clearsMask && refs.size() == 3) found.add(m);
            }
        }
        return GameClassMetadata.bind(text, GameClassMetadata.unique(found, "highlight reset"));
    }

    static MethodHandle highlightColor(Class<?> text, boolean write) throws ReflectiveOperationException {
        GameClassMetadata meta = require(text);
        List<GameClassMetadata.Member> setters = new ArrayList<GameClassMetadata.Member>();
        for (GameClassMetadata.Member m : meta.methods) {
            if (m.isStatic() || !m.desc.equals("(Ljava/awt/Color;)V")) continue;
            List<GameClassMetadata.Ref> refs = meta.refs(m);
            if (refs.size() >= 2 && refs.get(0).tag == 181 && refs.get(0).desc.equals("Ljava/awt/Color;")
                    && refs.get(1).tag == 181 && refs.get(1).desc.equals("[Ljava/awt/Color;")) setters.add(m);
        }
        GameClassMetadata.Member setter = GameClassMetadata.unique(setters, "highlight color setter");
        if (write) return GameClassMetadata.bind(text, setter);
        GameClassMetadata.Ref color = meta.refs(setter).get(0);
        List<GameClassMetadata.Member> getters = new ArrayList<GameClassMetadata.Member>();
        for (GameClassMetadata.Member m : meta.methods) {
            if (m.isStatic() || !m.desc.equals("()Ljava/awt/Color;")) continue;
            List<GameClassMetadata.Ref> refs = meta.refs(m);
            if (refs.size() == 1 && refs.get(0).tag == 180 && refs.get(0).name.equals(color.name)) getters.add(m);
        }
        return GameClassMetadata.bind(text, GameClassMetadata.unique(getters, "highlight color getter"));
    }

    static MethodHandle oneArgument(Class<?> c, String name) throws ReflectiveOperationException {
        GameClassMetadata.Member m = GameClassMetadata.findMethod(c, name, 1);
        if (m == null) throw new NoSuchMethodException(c.getName() + "." + name);
        return GameClassMetadata.bind(c, m);
    }

    static boolean isCombatMenu(Class<?> c) {
        try {
            GameClassMetadata meta = GameClassMetadata.of(c);
            if (meta == null || !meta.hasMethod("dialogDismissed")) return false;
            GameClassMetadata.Member mode = meta.method("getMode", null);
            if (mode == null || !mode.desc.startsWith("()L")) return false;
            GameClassMetadata kind = GameClassMetadata.of(c.getClassLoader(),
                    mode.desc.substring(3, mode.desc.length() - 1).replace('/', '.'));
            if (kind == null || !"java.lang.Enum".equals(kind.superName)) return false;
            return kind.usesString(kind.method("<clinit>", null), "CAMPAIGN_VICTORY");
        } catch (RuntimeException e) {
            return false;
        }
    }
}
