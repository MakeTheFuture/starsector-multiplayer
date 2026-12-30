package com.makethefuture.multiplayer;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Reads class metadata as resources, without initializing classes or using java.lang.reflect. */
final class GameClassMetadata {
    static final class Member {
        final String owner, name, desc, signature;
        final int access;
        final byte[] code;

        Member(String owner, int access, String name, String desc, String signature, byte[] code) {
            this.owner = owner;
            this.access = access;
            this.name = name;
            this.desc = desc;
            this.signature = signature;
            this.code = code;
        }

        boolean isStatic() { return (access & 0x0008) != 0; }
        boolean isFinal() { return (access & 0x0010) != 0; }
        boolean isPublic() { return (access & 0x0001) != 0; }
    }

    static final class Ref {
        final int tag;
        final String owner, name, desc;
        final int offset;

        Ref(int tag, String owner, String name, String desc, int offset) {
            this.tag = tag;
            this.owner = owner;
            this.name = name;
            this.desc = desc;
            this.offset = offset;
        }
    }

    final String name, superName;
    final int access;
    final List<String> interfaces = new ArrayList<String>();
    final List<Member> fields = new ArrayList<Member>();
    final List<Member> methods = new ArrayList<Member>();
    final Set<String> linkedClasses = new LinkedHashSet<String>();
    private final int[] tags;
    private final int[] first;
    private final int[] second;
    private final String[] utf;

    private static final Map<ClassLoader, Map<String, GameClassMetadata>> CACHE =
            new WeakHashMap<ClassLoader, Map<String, GameClassMetadata>>();
    private static final int MAX_CLASS_BYTES = 4 * 1024 * 1024;

    private static final class Bytes {
        private final byte[] b;
        private int p;

        Bytes(byte[] b) { this.b = b; }

        private void need(int n) throws IOException {
            if (n < 0 || n > b.length - p) throw new IOException("Truncated class metadata");
        }

        int u1() throws IOException {
            need(1);
            return b[p++] & 0xFF;
        }

        int u2() throws IOException {
            need(2);
            int v = ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
            p += 2;
            return v;
        }

        int i4() throws IOException {
            need(4);
            int v = ((b[p] & 0xFF) << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF);
            p += 4;
            return v;
        }

        void skip(int n) throws IOException {
            need(n);
            p += n;
        }

        byte[] readBytes(int n) throws IOException {
            need(n);
            byte[] out = java.util.Arrays.copyOfRange(b, p, p + n);
            p += n;
            return out;
        }

        String utf() throws IOException {
            int len = u2();
            need(len);
            int end = p + len;
            char[] out = new char[len];
            int count = 0;
            while (p < end) {
                int c = b[p++] & 0xFF;
                if (c < 0x80) {
                    out[count++] = (char) c;
                } else if ((c & 0xE0) == 0xC0) {
                    if (p >= end) throw new IOException("Malformed UTF-8 in class metadata");
                    int c2 = b[p++] & 0xFF;
                    if ((c2 & 0xC0) != 0x80) throw new IOException("Malformed UTF-8 in class metadata");
                    out[count++] = (char) (((c & 0x1F) << 6) | (c2 & 0x3F));
                } else if ((c & 0xF0) == 0xE0) {
                    if (p + 1 >= end) throw new IOException("Malformed UTF-8 in class metadata");
                    int c2 = b[p++] & 0xFF;
                    int c3 = b[p++] & 0xFF;
                    if ((c2 & 0xC0) != 0x80 || (c3 & 0xC0) != 0x80) throw new IOException("Malformed UTF-8 in class metadata");
                    out[count++] = (char) (((c & 0x0F) << 12) | ((c2 & 0x3F) << 6) | (c3 & 0x3F));
                } else {
                    throw new IOException("Malformed UTF-8 in class metadata");
                }
            }
            return new String(out, 0, count);
        }
    }

    private GameClassMetadata(byte[] bytes) throws IOException {
        Bytes in = new Bytes(bytes);
        if (in.i4() != 0xCAFEBABE) throw new IOException("Invalid class metadata");
        in.i4();
        int count = in.u2();
        tags = new int[count];
        first = new int[count];
        second = new int[count];
        utf = new String[count];
        for (int i = 1; i < count; i++) {
            int t = in.u1();
            tags[i] = t;
            switch (t) {
                case 1: utf[i] = in.utf(); break;
                case 3: case 4: in.skip(4); break;
                case 5: case 6: in.skip(8); i++; break;
                case 7: case 8: case 16: case 19: case 20: first[i] = in.u2(); break;
                case 9: case 10: case 11: case 12: case 17: case 18:
                    first[i] = in.u2();
                    second[i] = in.u2();
                    break;
                case 15: in.skip(3); break;
                default: throw new IOException("Unsupported class metadata entry");
            }
        }
        try {
            access = in.u2();
            name = className(in.u2());
            superName = className(in.u2());
            int ni = in.u2();
            for (int i = 0; i < ni; i++) interfaces.add(className(in.u2()));
            readMembers(in, fields, false);
            readMembers(in, methods, true);
            for (int i = 1; i < count; i++) {
                if (tags[i] == 7) {
                    String c = className(i);
                    if (c.startsWith("com.fs.")) linkedClasses.add(c);
                    else if (c.startsWith("[")) addDescriptorClasses(c);
                } else if (tags[i] == 1 && utf[i] != null && utf[i].indexOf("Lcom/fs/") >= 0) {
                    addDescriptorClasses(utf[i]);
                }
            }
        } catch (RuntimeException e) {
            throw new IOException("Invalid class metadata", e);
        }
    }

    private void addDescriptorClasses(String s) {
        int p = 0;
        while ((p = s.indexOf("Lcom/fs/", p)) >= 0) {
            int end = s.indexOf(';', p);
            if (end < 0) break;
            String c = s.substring(p + 1, end);
            int generic = c.indexOf('<');
            if (generic >= 0) {
                c = c.substring(0, generic);
                end = p + 1 + generic;
            }
            linkedClasses.add(c.replace('/', '.'));
            p = end + 1;
        }
    }

    private String text(int i) {
        return i == 0 ? null : utf[i];
    }

    private String className(int i) {
        return i == 0 ? null : utf[first[i]].replace('/', '.');
    }

    private void readMembers(Bytes in, List<Member> out, boolean method) throws IOException {
        int count = in.u2();
        for (int i = 0; i < count; i++) {
            int flags = in.u2();
            String memberName = text(in.u2());
            String desc = text(in.u2());
            String signature = "";
            byte[] code = new byte[0];
            int attrs = in.u2();
            for (int a = 0; a < attrs; a++) {
                String attr = text(in.u2());
                int len = in.i4();
                if (len < 0 || len > MAX_CLASS_BYTES) throw new IOException("Invalid class attribute");
                if ("Signature".equals(attr) && len == 2) {
                    signature = text(in.u2());
                } else if (method && "Code".equals(attr) && len >= 12) {
                    in.skip(4);
                    int size = in.i4();
                    if (size < 0 || size > len - 12) throw new IOException("Invalid method metadata");
                    code = in.readBytes(size);
                    in.skip(len - 8 - size);
                } else {
                    in.skip(len);
                }
            }
            out.add(new Member(name, flags, memberName, desc, signature, code));
        }
    }

    static byte[] readAll(InputStream in) throws IOException {
        byte[] data = new byte[8192];
        int size = 0;
        while (true) {
            int n = in.read(data, size, data.length - size);
            if (n < 0) break;
            size += n;
            if (size == data.length) {
                if (size >= MAX_CLASS_BYTES) throw new IOException("Class metadata exceeds size limit");
                data = java.util.Arrays.copyOf(data, size * 2);
            }
        }
        return java.util.Arrays.copyOf(data, size);
    }

    boolean hasUtf(String needle) {
        if (needle == null) return false;
        for (int i = 1; i < utf.length; i++) {
            if (needle.equals(utf[i])) return true;
        }
        return false;
    }

    static GameClassMetadata parse(byte[] bytes) throws IOException {
        return new GameClassMetadata(bytes);
    }

    static synchronized GameClassMetadata of(ClassLoader loader, String className) {
        if (className == null || className.isEmpty()) return null;
        if (loader == null) loader = GameClassMetadata.class.getClassLoader();
        Map<String, GameClassMetadata> cache = CACHE.get(loader);
        if (cache == null) {
            cache = new java.util.HashMap<String, GameClassMetadata>();
            CACHE.put(loader, cache);
        }
        GameClassMetadata found = cache.get(className);
        if (found != null) return found;
        String path = className.replace('.', '/') + ".class";
        try (InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(path)
                : loader.getResourceAsStream(path)) {
            if (in == null) return null;
            found = parse(readAll(in));
            if (cache.size() >= 4096) cache.clear();
            cache.put(className, found);
            return found;
        } catch (SecurityException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static GameClassMetadata of(Class<?> c) {
        return c == null ? null : of(c.getClassLoader(), c.getName());
    }

    Member method(String methodName, String desc) {
        for (Member m : methods) {
            if (m.name.equals(methodName) && (desc == null || m.desc.equals(desc))) return m;
        }
        return null;
    }

    boolean hasMethod(String methodName) {
        return method(methodName, null) != null;
    }

    List<Ref> refs(Member m) {
        if (m == null) return Collections.emptyList();
        List<Ref> out = new ArrayList<Ref>();
        byte[] b = m.code;
        try {
            int p = 0;
            while (p < b.length) {
                int op = b[p] & 255;
                int len = length(b, p, op);
                if (op >= 178 && op <= 186) {
                    int idx = ((b[p + 1] & 255) << 8) | (b[p + 2] & 255);
                    int nt = second[idx];
                    out.add(new Ref(op, className(first[idx]), text(first[nt]), text(second[nt]), p));
                }
                if (len <= 0) break;
                p += len;
            }
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
        return out;
    }

    private static int readInt(byte[] b, int p) {
        return ((b[p] & 255) << 24) | ((b[p + 1] & 255) << 16) | ((b[p + 2] & 255) << 8) | (b[p + 3] & 255);
    }

    private static int length(byte[] b, int p, int op) {
        if (op == 170) {
            int q = (p + 4) & ~3;
            return q + 12 + (readInt(b, q + 8) - readInt(b, q + 4) + 1) * 4 - p;
        }
        if (op == 171) {
            int q = (p + 4) & ~3;
            return q + 8 + readInt(b, q + 4) * 8 - p;
        }
        if (op == 196) return (b[p + 1] & 255) == 132 ? 6 : 4;
        if (op == 16 || op == 18 || (op >= 21 && op <= 25) || (op >= 54 && op <= 58)
                || op == 169 || op == 188) return 2;
        if (op == 17 || op == 19 || op == 20 || op == 132 || (op >= 153 && op <= 168)
                || (op >= 178 && op <= 184) || op == 187 || op == 189 || op == 192 || op == 193
                || op == 198 || op == 199) return 3;
        if (op == 185 || op == 186 || op == 200 || op == 201) return 5;
        if (op == 197) return 4;
        return 1;
    }

    /** Finds the writable field directly returned by a named getter. */
    static Member backingField(Class<?> c, String getter, Class<?> type) throws ReflectiveOperationException {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            GameClassMetadata meta = of(k);
            if (meta == null) continue;
            for (Member m : meta.methods) {
                if (!m.name.equals(getter) || !m.desc.startsWith("()") || m.isStatic()) continue;
                byte[] b = m.code;
                int ret;
                if (!type.isPrimitive()) ret = 176; // areturn
                else if (type == long.class) ret = 173;
                else if (type == float.class) ret = 174;
                else if (type == double.class) ret = 175;
                else ret = 172; // ireturn: boolean, byte, char, short, int
                if (b.length != 5 || b[0] != 0x2a || (b[1] & 255) != 180 || (b[4] & 255) != ret) continue;
                List<Ref> refs = meta.refs(m);
                if (refs.size() != 1) continue;
                Ref r = refs.get(0);
                for (Class<?> owner = k; owner != null && owner != Object.class; owner = owner.getSuperclass()) {
                    if (!owner.getName().equals(r.owner)) continue;
                    GameClassMetadata om = of(owner);
                    if (om == null) break;
                    for (Member f : om.fields) {
                        if (f.name.equals(r.name) && f.desc.equals(r.desc) && !f.isStatic() && !f.isFinal()
                                && f.desc.equals(type.descriptorString())) return f;
                    }
                }
            }
        }
        throw new NoSuchFieldException("Could not identify the field behind " + getter);
    }

    static Class<?> load(ClassLoader loader, String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    static MethodHandle setter(ClassLoader loader, Member f, Class<?> type) throws ReflectiveOperationException {
        Class<?> owner = load(loader, f.owner);
        return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findSetter(owner, f.name, type);
    }

    static MethodHandle getter(ClassLoader loader, Member f, Class<?> type) throws ReflectiveOperationException {
        Class<?> owner = load(loader, f.owner);
        MethodHandles.Lookup l = MethodHandles.privateLookupIn(owner, MethodHandles.lookup());
        return f.isStatic() ? l.findStaticGetter(owner, f.name, type) : l.findGetter(owner, f.name, type);
    }

    static MethodHandle virtual(Class<?> c, String name, Class<?> ret, Class<?>... args)
            throws ReflectiveOperationException {
        MethodType type = MethodType.methodType(ret, args);
        try {
            return MethodHandles.publicLookup().findVirtual(c, name, type);
        } catch (IllegalAccessException e) {
            return MethodHandles.privateLookupIn(c, MethodHandles.lookup()).findVirtual(c, name, type);
        }
    }
    boolean usesString(Member m, String value) {
        if (m == null) return false;
        byte[] b = m.code;
        try {
            for (int p = 0; p < b.length;) {
                int op = b[p] & 255;
                int idx = -1;
                if (op == 18) idx = b[p + 1] & 255;
                else if (op == 19) idx = ((b[p + 1] & 255) << 8) | (b[p + 2] & 255);
                if (idx > 0 && tags[idx] == 8 && value.equals(text(first[idx]))) return true;
                int len = length(b, p, op);
                if (len <= 0) break;
                p += len;
            }
        } catch (RuntimeException e) {
            return false;
        }
        return false;
    }

    static Member field(ClassLoader loader, Ref r) {
        if (r == null) return null;
        GameClassMetadata meta = of(loader, r.owner);
        if (meta == null) return null;
        for (Member f : meta.fields) {
            if (f.name.equals(r.name) && f.desc.equals(r.desc)) return f;
        }
        return null;
    }

    /** Resolves a descriptor without initializing the referenced class. */
    static Class<?> type(ClassLoader loader, String desc) throws ClassNotFoundException {
        return MethodType.fromMethodDescriptorString("()" + desc, loader).returnType();
    }

    static MethodType methodType(ClassLoader loader, String desc) throws ReflectiveOperationException {
        try {
            return MethodType.fromMethodDescriptorString(desc, loader);
        } catch (TypeNotPresentException e) {
            throw new ClassNotFoundException("Could not load a game method type", e);
        }
    }

    /** Finds a named method in the live class hierarchy, including interfaces. */
    static Member findMethod(Class<?> c, String name, int parameterCount) {
        if (c == null) return null;
        java.util.ArrayDeque<Class<?>> queue = new java.util.ArrayDeque<Class<?>>();
        Set<Class<?>> seen = new java.util.HashSet<Class<?>>();
        queue.add(c);
        Member fallback = null;
        while (!queue.isEmpty()) {
            Class<?> k = queue.removeFirst();
            if (!seen.add(k)) continue;
            GameClassMetadata meta = of(k);
            if (meta != null) {
                for (Member m : meta.methods) {
                    if (!m.name.equals(name) || m.isStatic()) continue;
                    if (parameterCount >= 0 && parameterCount(m.desc) != parameterCount) continue;
                    if (m.isPublic() && (meta.access & 1) != 0) return m;
                    if (fallback == null) fallback = m;
                }
            }
            if (k.getSuperclass() != null) queue.addLast(k.getSuperclass());
            Collections.addAll(queue, k.getInterfaces());
        }
        return fallback;
    }

    static int parameterCount(String desc) {
        int count = 0;
        for (int i = 1; i < desc.length() && desc.charAt(i) != ')'; i++) {
            while (desc.charAt(i) == '[') i++;
            if (desc.charAt(i) == 'L') i = desc.indexOf(';', i);
            count++;
        }
        return count;
    }

    static Class<?> returnType(Class<?> c, String name) throws ReflectiveOperationException {
        Member m = findMethod(c, name, 0);
        if (m == null) throw new NoSuchMethodException(c.getName() + "." + name);
        return type(c.getClassLoader(), m.desc.substring(2));
    }

    static MethodHandle bind(Class<?> receiver, Member m) throws ReflectiveOperationException {
        ClassLoader loader = receiver.getClassLoader();
        MethodType type = methodType(loader, m.desc);
        Class<?> owner = load(loader, m.owner);
        try {
            return MethodHandles.publicLookup().findVirtual(owner, m.name, type);
        } catch (IllegalAccessException e) {
            return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVirtual(owner, m.name, type);
        }
    }

    static MethodHandle zeroArg(Class<?> c, String name) throws ReflectiveOperationException {
        Member m = findMethod(c, name, 0);
        if (m == null) throw new NoSuchMethodException(c.getName() + "." + name);
        return bind(c, m);
    }

    static <T> T unique(List<T> values, String description) throws NoSuchMethodException {
        if (values.size() != 1) {
            throw new NoSuchMethodException((values.isEmpty() ? "Could not identify " : "Ambiguous ") + description);
        }
        return values.get(0);
    }

}
