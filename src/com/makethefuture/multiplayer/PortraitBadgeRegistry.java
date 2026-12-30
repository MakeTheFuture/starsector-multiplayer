package com.makethefuture.multiplayer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fs.starfarer.api.characters.PersonAPI;

/** Transient mapping between verified human captains and runtime portrait textures. */
public final class PortraitBadgeRegistry {
    public static final String PREFIX = "mp_badge://";
    public static final int MAX_PLAYERS = 8;

    public interface Backend {
        void create(String key, String original, PortraitBadgeCompositor.Role role) throws Throwable;
        /** Restore unbadged pixels and unregister the key, retaining the GL texture until later. */
        void retire(String key);
        /** Delete retired GL textures when previous UI can no longer use them. */
        void flushRetired();
    }

    private static final class Entry {
        String owner;
        String original;
        String key;
        PortraitBadgeCompositor.Role role;
    }

    private final Backend backend;
    private final Map<PersonAPI, Entry> people = new IdentityHashMap<PersonAPI, Entry>();
    private final Map<String, Integer> textures = new LinkedHashMap<String, Integer>();
    private boolean saving;

    public PortraitBadgeRegistry(Backend backend) {
        this.backend = backend;
    }

    public static boolean isSynthetic(String path) {
        return path != null && path.startsWith(PREFIX);
    }

    public static boolean isValidPath(String path) {
        if (path == null || path.isEmpty() || path.length() > 256 || !path.startsWith("graphics/")) return false;
        if (path.contains("..") || path.contains("//")) return false;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (Character.isISOControl(c) || c == '\\' || c == ':' || c == '%' || c == '?' || c == '#') return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp");
    }

    public static String keyFor(String path, PortraitBadgeCompositor.Role role) {
        if (!isValidPath(path) || role == null) return null;
        String prefix;
        switch (role) {
            case HOST: prefix = "host/"; break;
            case RIDER: prefix = "rider/"; break;
            case SHIP: prefix = "ship/"; break;
            case FLEET: prefix = "fleet/"; break;
            case SPECTATOR: prefix = "spectator/"; break;
            default: return null;
        }
        return PREFIX + prefix + path;
    }

    /** Stateless, so it also works after the texture cache has been cleared. */
    public static String unwrap(String path) {
        if (!isSynthetic(path)) return path;
        for (String role : new String[] {"host/", "rider/", "ship/", "fleet/", "spectator/"}) {
            String prefix = PREFIX + role;
            if (path.startsWith(prefix)) {
                String real = path.substring(prefix.length());
                return isValidPath(real) ? real : "";
            }
        }
        return "";
    }

    public synchronized int size() { return people.size(); }
    public synchronized boolean isSaving() { return saving; }

    public synchronized String originalFor(PersonAPI person) {
        if (person == null) return null;
        Entry e = people.get(person);
        String current = person.getPortraitSprite();
        if (isSynthetic(current)) {
            if (e != null && current.equals(e.key)) return e.original;
            return unwrap(current);
        }
        return current;
    }

    public synchronized boolean assign(String owner, PersonAPI person, PortraitBadgeCompositor.Role role, boolean human) {
        if (person == null) return false;
        String current = person.getPortraitSprite();
        boolean ai = person.isDefault() || (person.getAICoreId() != null && !person.getAICoreId().isEmpty());
        if (!human || ai) {
            if (people.containsKey(person)) remove(person);
            else if (isSynthetic(current)) person.setPortraitSprite(unwrap(current));
            return false;
        }
        if (saving || owner == null || owner.trim().isEmpty() || role == null) return false;

        Entry existing = people.get(person);
        if (existing != null && !existing.owner.equals(owner)) {
            remove(person);
            existing = null;
            current = person.getPortraitSprite();
        }
        String original = originalFor(person);
        if (!isValidPath(original)) {
            if (existing != null) remove(person);
            else if (isSynthetic(current)) person.setPortraitSprite("");
            return false;
        }

        String key = keyFor(original, role);
        if (existing != null && key.equals(existing.key)) {
            if (!key.equals(person.getPortraitSprite())) person.setPortraitSprite(key);
            return true;
        }

        Set<String> owners = new LinkedHashSet<String>();
        for (Entry e : people.values()) owners.add(e.owner);
        if (!owners.contains(owner) && owners.size() >= MAX_PLAYERS) {
            if (isSynthetic(current)) person.setPortraitSprite(original);
            return false;
        }

        if (!textures.containsKey(key)) {
            try {
                if (people.isEmpty()) backend.flushRetired();
                backend.create(key, original, role);
                textures.put(key, Integer.valueOf(0));
            } catch (Throwable t) { // THROWABLE-EXEMPT: Backend.create declares throws Throwable for MethodHandles.invoke()
                if (existing != null) remove(person);
                person.setPortraitSprite(original);
                MpTestMode.onCaughtError("portrait-badge-registry", t);
                return false;
            }
        }
        textures.put(key, Integer.valueOf(textures.get(key).intValue() + 1));
        if (existing != null) {
            people.remove(person);
            dropTexture(existing.key);
        }
        Entry e = new Entry();
        e.owner = owner;
        e.original = original;
        e.key = key;
        e.role = role;
        people.put(person, e);
        try {
            person.setPortraitSprite(key);
        } catch (RuntimeException ex) {
            remove(person);
            return false;
        }
        return true;
    }

    /** Updates a portrait from sync data without discarding an unchanged badge. */
    public synchronized void setPortrait(PersonAPI person, String path) {
        if (person == null) return;
        String real = unwrap(path);
        Entry e = people.get(person);
        if (e != null && real != null && real.equals(e.original) && !saving && e.key.equals(person.getPortraitSprite())) {
            return;
        }
        person.setPortraitSprite(real);
    }

    public synchronized void beforeSave() {
        saving = true;
        for (Map.Entry<PersonAPI, Entry> it : people.entrySet()) {
            PersonAPI p = it.getKey();
            Entry e = it.getValue();
            String current = p.getPortraitSprite();
            if (!isSynthetic(current)) {
                if (current != null && isValidPath(current)) e.original = current;
                else if (current == null || current.isEmpty()) e.original = current;
            } else {
                p.setPortraitSprite(e.original);
            }
        }
    }

    public synchronized void afterSave() {
        if (!saving) return;
        saving = false;
        for (Map.Entry<PersonAPI, Entry> it : people.entrySet()) {
            PersonAPI p = it.getKey();
            Entry e = it.getValue();
            String current = p.getPortraitSprite();
            if (e.original != null && e.original.equals(current) && e.key.equals(keyFor(current, e.role))) {
                p.setPortraitSprite(e.key);
            }
        }
    }

    public synchronized void release(String owner) {
        for (PersonAPI p : new ArrayList<PersonAPI>(people.keySet())) {
            Entry e = people.get(p);
            if (e != null && e.owner.equals(owner)) remove(p);
        }
    }

    public synchronized void releasePerson(PersonAPI person) {
        if (person != null && people.containsKey(person)) remove(person);
    }

    /** Restores tracked people whose owners are no longer connected. */
    public synchronized void retainOwners(Set<String> owners) {
        Set<String> keep = owners == null ? Collections.<String>emptySet() : owners;
        for (PersonAPI p : new ArrayList<PersonAPI>(people.keySet())) {
            if (!keep.contains(people.get(p).owner)) remove(p);
        }
    }

    public synchronized boolean contains(PersonAPI person) {
        return person != null && people.containsKey(person);
    }

    /** Restores every captain and unregisters every synthetic texture. GPU deletion is deferred. */
    public synchronized void disconnect() {
        for (PersonAPI p : new ArrayList<PersonAPI>(people.keySet())) remove(p);
        Iterator<String> it = textures.keySet().iterator();
        while (it.hasNext()) {
            String key = it.next();
            it.remove();
            backend.retire(key);
        }
        saving = false;
    }

    public synchronized void flushRetired() {
        backend.flushRetired();
    }

    private void remove(PersonAPI p) {
        Entry e = people.remove(p);
        if (e == null) return;
        try {
            String current = p.getPortraitSprite();
            if (isSynthetic(current)) {
                p.setPortraitSprite(current.equals(e.key) ? e.original : unwrap(current));
            }
        } catch (RuntimeException ignored) {
            // Continue restoring the remaining captains.
        } finally {
            dropTexture(e.key);
        }
    }

    private void dropTexture(String key) {
        Integer n = textures.get(key);
        if (n == null) return;
        if (n.intValue() <= 1) {
            textures.remove(key);
            backend.retire(key);
        } else {
            textures.put(key, Integer.valueOf(n.intValue() - 1));
        }
    }
}
