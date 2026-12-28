package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.log4j.Logger;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.SettingsAPI;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.SectorAPI;
import com.fs.starfarer.api.characters.PersonAPI;
import com.fs.starfarer.api.combat.CombatEngineAPI;
import com.fs.starfarer.api.combat.ShipAPI;
import com.fs.starfarer.api.fleet.FleetMemberAPI;
import com.fs.starfarer.api.graphics.SpriteAPI;
import com.makethefuture.multiplayer.PortraitBadgeCompositor.Role;
import com.makethefuture.multiplayer.net.RiderProtocol;

/**
 * Runtime-only human captain badges. Starsector 0.98.5a-RC10 resolves every portrait path
 * through the texture manager's map, so registering a separate Texture there reaches all
 * vanilla screens without writing files or changing shared vanilla textures.
 */
public final class HumanPortraitBadgeController {
    private static final Logger log = Logger.getLogger(HumanPortraitBadgeController.class);
    private static final String MANAGER = "com.fs.graphics.oOoOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOOO";
    private static final String STAR = "graphics/icons/insignia/24x_star.png";

    private static final class SwitchBackend implements PortraitBadgeRegistry.Backend {
        PortraitBadgeRegistry.Backend delegate = new GlBackend();
        public void create(String key, String original, Role role) throws Throwable { delegate.create(key, original, role); }
        public void retire(String key) { delegate.retire(key); }
        public void flushRetired() { delegate.flushRetired(); }
    }

    private static final SwitchBackend BACKEND = new SwitchBackend();
    private static final PortraitBadgeRegistry REGISTRY = new PortraitBadgeRegistry(BACKEND);
    private static final Map<String, Long> failures = new HashMap<String, Long>();

    private HumanPortraitBadgeController() {}

    static PortraitBadgeRegistry registry() { return REGISTRY; }

    static synchronized void installBackendForTests(PortraitBadgeRegistry.Backend backend) {
        REGISTRY.disconnect();
        REGISTRY.flushRetired();
        BACKEND.delegate = backend == null ? new GlBackend() : backend;
        failures.clear();
    }

    /** Returns the real portrait path for network transmission or persistence. */
    public static String unwrapOriginalPath(String spritePath) {
        return PortraitBadgeRegistry.unwrap(spritePath);
    }

    static String originalPath(PersonAPI person) {
        if (person == null) return null;
        return unwrapOriginalPath(REGISTRY.originalFor(person));
    }

    static String originalPathOrEmpty(PersonAPI person) {
        String p = originalPath(person);
        return p == null ? "" : p;
    }

    /** Applies a portrait received from synchronization, preserving an equivalent active badge. */
    static void setPortrait(PersonAPI person, String path) {
        REGISTRY.setPortrait(person, path);
    }

    static boolean active(MultiplayerSession session) {
        return session != null && (session.isLinked() || session.isHosting());
    }

    static void beforeSave(SectorAPI sector) {
        REGISTRY.beforeSave();
        if (sector != null) {
            try {
                // Defensive sweep for copies made by other code.
                Set<PersonAPI> seen = Collections.newSetFromMap(new IdentityHashMap<PersonAPI, Boolean>());
                collectFleet(sector.getPlayerFleet(), seen);
                if (sector.getPlayerPerson() != null) seen.add(sector.getPlayerPerson());
                for (PersonAPI p : seen) {
                    if (PortraitBadgeRegistry.isSynthetic(p.getPortraitSprite())) {
                        p.setPortraitSprite(originalPath(p));
                    }
                }
            } catch (RuntimeException e) {
                log.warn("Multiplayer: portrait save sweep failed", e);
            }
        }
    }

    static void afterSave() {
        REGISTRY.afterSave();
    }

    /** Restores portraits immediately; retained vanilla widgets keep an unbadged live texture. */
    static void disconnect() {
        REGISTRY.disconnect();
        synchronized (failures) { failures.clear(); }
    }

    static void onLoad() {
        disconnect();
        REGISTRY.flushRetired();
    }

    static void releasePerson(PersonAPI person) {
        REGISTRY.releasePerson(person);
    }

    private static void collectFleet(CampaignFleetAPI fleet, Set<PersonAPI> out) {
        if (fleet == null) return;
        if (fleet.getCommander() != null) out.add(fleet.getCommander());
        if (fleet.getFleetData() == null) return;
        for (FleetMemberAPI m : fleet.getFleetData().getMembersListCopy()) {
            if (m != null && m.getCaptain() != null) out.add(m.getCaptain());
        }
    }

    private static final class Desired {
        final String owner;
        final Role role;
        Desired(String owner, Role role) { this.owner = owner; this.role = role; }
    }

    private static String localRiderOwner(MultiplayerSession session) {
        String key = RiderProtocol.ownerKeyFor(MultiplayerHelperClient.getLocalNodeId(), session.getMyPeerId());
        return "rider:" + RiderProtocol.riderOfficerPersonId(key);
    }

    private static Map<String, Desired> roster(MultiplayerSession session) {
        // Maps known rider officer ids to their owner.
        Map<String, Desired> riders = new LinkedHashMap<String, Desired>();
        if (!session.isHostSide() && RiderFleetController.get().isLocalRider()) {
            String owner = localRiderOwner(session);
            riders.put(owner.substring("rider:".length()), new Desired(owner, Role.RIDER));
        }
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp == null || rp.id == null || !RiderProtocol.isRiderPeer(rp.riderOf)) continue;
            String id = RiderProtocol.riderOfficerPersonId(RiderProtocol.ownerKeyFor(session.getPeerNodeId(rp.id), rp.id));
            riders.put(id, new Desired("rider:" + id, Role.RIDER));
        }
        return riders;
    }

    private static void addFleet(CampaignFleetAPI fleet, List<PersonAPI> out) {
        if (fleet == null) return;
        try {
            if (fleet.getCommander() != null) out.add(fleet.getCommander());
            if (fleet.getFleetData() != null) {
                for (FleetMemberAPI m : fleet.getFleetData().getMembersListCopy()) {
                    if (m != null && m.getCaptain() != null) out.add(m.getCaptain());
                }
            }
        } catch (RuntimeException ignored) {}
    }

    /** Called at the end of the campaign tick, after fleet and profile synchronization. */
    static void advance(SectorAPI sector, MultiplayerSession session, PartnerFleetRegistry partners) {
        try {
            if (!active(session)) {
                if (REGISTRY.size() > 0) disconnect();
                processPending();
                return;
            }
            if (sector == null || REGISTRY.isSaving()) return;
            processPending();

            boolean hostSide = session.isHostSide();
            boolean localRider = !hostSide && RiderFleetController.get().isLocalRider();
            Map<String, Desired> riders = roster(session);
            Map<PersonAPI, Desired> desired = new IdentityHashMap<PersonAPI, Desired>();
            List<PersonAPI> order = new ArrayList<PersonAPI>();

            PersonAPI local = sector.getPlayerPerson();
            Desired localDesired = hostSide ? new Desired("host", Role.HOST)
                    : localRider ? new Desired(localRiderOwner(session), Role.RIDER)
                    : new Desired("local:" + session.localPeerId(), Role.RIDER);
            put(desired, order, local, localDesired);

            List<PersonAPI> candidates = new ArrayList<PersonAPI>();
            addFleet(sector.getPlayerFleet(), candidates);
            for (FleetMemberAPI m : SharedFleetMirrorController.get().stashedMembersForPortraits()) {
                if (m != null && m.getCaptain() != null) candidates.add(m.getCaptain());
            }

            for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
                if (rp == null || rp.id == null || partners == null) continue;
                CampaignFleetAPI f = partners.getFleetForPeer(rp.id);
                if (f == null || f == sector.getPlayerFleet()) continue;
                addFleet(f, candidates);
                PersonAPI commander = f.getCommander();
                if (commander != null && !commander.isDefault() && !commander.isPlayer()
                        && ("mtf_mp_profile_" + rp.id).equals(commander.getId())) {
                    boolean isHost = MultiplayerSession.HOST_PEER_ID.equals(rp.id);
                    put(desired, order, commander, new Desired(isHost ? "host" : "peer:" + rp.id,
                            isHost ? Role.HOST : Role.RIDER));
                    FleetMemberAPI flag = f.getFlagship();
                    PersonAPI captain = flag == null ? null : flag.getCaptain();
                    if (captain != null && captain == commander) {
                        put(desired, order, captain, desired.get(commander));
                    }
                }
            }

            for (PersonAPI p : candidates) classify(p, local, localRider, riders, desired, order);
            apply(desired, order, session, riders, false);
        } catch (RuntimeException | LinkageError e) {
            log.warn("Multiplayer: human portrait badge update failed", e);
        }
    }

    private static void classify(PersonAPI p, PersonAPI local, boolean localRider, Map<String, Desired> riders,
                                 Map<PersonAPI, Desired> desired, List<PersonAPI> order) {
        if (p == null || p == local || desired.containsKey(p) || p.isDefault()) return;
        String id = p.getId();
        if (id == null) return;
        if (localRider && "@player".equals(id) && !p.isPlayer()) {
            put(desired, order, p, new Desired("host", Role.HOST));
            return;
        }
        Desired d = riders.get(id);
        if (d != null && !p.isPlayer()) put(desired, order, p, d);
    }

    private static void put(Map<PersonAPI, Desired> desired, List<PersonAPI> order, PersonAPI p, Desired d) {
        if (p == null || d == null) return;
        if (!desired.containsKey(p)) order.add(p);
        desired.put(p, d);
    }

    /** Marks combat copies of known human captains. */
    static void advanceCombat(CombatEngineAPI engine, MultiplayerSession session) {
        try {
            if (!active(session)) {
                if (REGISTRY.size() > 0) disconnect();
                processPending();
                return;
            }
            if (engine == null || REGISTRY.isSaving()) return;
            processPending();
            SectorAPI sector = Global.getSector();
            PersonAPI local = sector == null ? null : sector.getPlayerPerson();
            boolean localRider = !session.isHostSide() && RiderFleetController.get().isLocalRider();
            Map<String, Desired> riders = roster(session);
            Map<PersonAPI, Desired> desired = new IdentityHashMap<PersonAPI, Desired>();
            List<PersonAPI> order = new ArrayList<PersonAPI>();
            for (ShipAPI s : engine.getShips()) {
                if (s == null || s.isFighter()) continue;
                PersonAPI p = s.getCaptain();
                classify(p, local, localRider, riders, desired, order);
                FleetMemberAPI m = s.getFleetMember();
                if (m != null) classify(m.getCaptain(), local, localRider, riders, desired, order);
            }
            apply(desired, order, session, riders, true);
        } catch (RuntimeException | LinkageError e) {
            log.warn("Multiplayer: combat portrait badge update failed", e);
        }
    }

    static void markCombatHost(PersonAPI person) {
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (person != null && active(session) && !REGISTRY.isSaving()) {
                assign(person, new Desired("host", Role.HOST));
            }
        } catch (RuntimeException | LinkageError e) {
            log.warn("Multiplayer: combat host portrait badge failed", e);
        }
    }

    /** Immediately marks a rider captain established by the Host or by a shared-fleet update. */
    static void markRider(PersonAPI person) {
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (person == null || !active(session) || REGISTRY.isSaving()) return;
            Desired d = roster(session).get(person.getId());
            if (d != null) assign(person, d);
        } catch (RuntimeException | LinkageError e) {
            log.warn("Multiplayer: rider portrait badge failed", e);
        }
    }

    static void markMirrored(String id, PersonAPI person, boolean riderLocal) {
        try {
            MultiplayerSession session = MultiplayerSession.get();
            if (person == null || !active(session) || REGISTRY.isSaving()) return;
            if (riderLocal && "@player".equals(id)) {
                if (person != Global.getSector().getPlayerPerson()) assign(person, new Desired("host", Role.HOST));
            } else {
                markRider(person);
            }
        } catch (RuntimeException | LinkageError e) {
            log.warn("Multiplayer: mirrored portrait badge failed", e);
        }
    }

    private static void apply(Map<PersonAPI, Desired> desired, List<PersonAPI> order, MultiplayerSession session,
                              Map<String, Desired> riders, boolean combat) {
        Set<String> owners = new LinkedHashSet<String>();
        owners.add("host");
        owners.add("local:" + session.localPeerId());
        for (Desired d : riders.values()) owners.add(d.owner);
        for (MultiplayerSession.RemotePeer rp : session.getRemotePeers()) {
            if (rp != null && rp.id != null) owners.add("peer:" + rp.id);
        }
        REGISTRY.retainOwners(owners);

        // Remove badges from people that are present but are no longer recognized as human captains.
        // Tracked people absent from this frame (for example ships stashed for battle) remain tracked
        // until their owner disconnects, and are still restored before saving.
        for (PersonAPI p : order) assign(p, desired.get(p));
    }

    private static void assign(PersonAPI p, Desired d) {
        if (p == null || d == null) return;
        String path = originalPath(p);
        String failureKey = d.owner + "|" + d.role + "|" + path;
        long now = System.currentTimeMillis();
        synchronized (failures) {
            Long until = failures.get(failureKey);
            if (until != null && now < until.longValue()) {
                if (PortraitBadgeRegistry.isSynthetic(p.getPortraitSprite()) && !REGISTRY.contains(p)) {
                    p.setPortraitSprite(unwrapOriginalPath(p.getPortraitSprite()));
                }
                return;
            }
        }
        boolean ok = REGISTRY.assign(d.owner, p, d.role, true);
        synchronized (failures) {
            if (ok) failures.remove(failureKey);
            else if (!REGISTRY.isSaving()) {
                if (failures.size() > 64) failures.clear();
                failures.put(failureKey, Long.valueOf(now + 5000L));
            }
        }
    }

    private static void processPending() {
        PortraitBadgeRegistry.Backend b = BACKEND.delegate;
        if (b instanceof GlBackend) ((GlBackend) b).processPending();
    }

    private static final class Pixels {
        final int[] data;
        final int width, height;
        Pixels(int[] data, int width, int height) { this.data = data; this.width = width; this.height = height; }
    }

    private static final class Resource {
        final int id;
        final Object texture;
        final int[] original;
        Resource(int id, Object texture, int[] original) {
            this.id = id;
            this.texture = texture;
            this.original = original;
        }
    }

    private static final class GlBackend implements PortraitBadgeRegistry.Backend {
        private final Map<String, Resource> live = new LinkedHashMap<String, Resource>();
        private final List<Resource> retired = new ArrayList<Resource>();
        private final List<Resource> pending = new ArrayList<Resource>();
        private volatile Thread renderThread;
        private Map<Object, Object> cache;
        private MethodHandle constructor, setWidth, setHeight, setTextureWidth, setTextureHeight, setStoreId;
        private Pixels star;

        @SuppressWarnings("unchecked")
        private void init() throws Throwable {
            if (cache != null) return;
            ClassLoader loader = HumanPortraitBadgeController.class.getClassLoader();
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> manager = Class.forName(MANAGER, true, loader);
            Class<?> texture = Class.forName("com.fs.graphics.Texture", true, loader);
            MethodHandle getCache = lookup.findStatic(manager, "super", MethodType.methodType(Map.class));
            constructor = lookup.findConstructor(texture, MethodType.methodType(void.class, int.class, int.class, String.class));
            MethodType intSetter = MethodType.methodType(void.class, int.class);
            setWidth = lookup.findVirtual(texture, "setWidth", intSetter);
            setHeight = lookup.findVirtual(texture, "setHeight", intSetter);
            setTextureWidth = lookup.findVirtual(texture, "setTextureWidth", intSetter);
            setTextureHeight = lookup.findVirtual(texture, "setTextureHeight", intSetter);
            setStoreId = lookup.findVirtual(texture, "setIdInTextureStore", MethodType.methodType(void.class, String.class));
            Object map = getCache.invoke();
            if (!(map instanceof Map)) throw new IllegalStateException("Starsector texture cache unavailable");
            cache = (Map<Object, Object>) map;
        }

        private boolean onRenderThread() {
            return renderThread == null || renderThread == Thread.currentThread();
        }

        public synchronized void create(String key, String original, Role role) throws Throwable {
            if (!onRenderThread()) throw new IllegalStateException("Portrait texture creation requires the render thread");
            int previous = 0;
            int[] store = null;
            int id = 0;
            try {
                init();
                if (cache.containsKey(key)) throw new IllegalStateException("Portrait texture key already in use");
                previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                store = savePixelStore();
                resetPixelStore();
                Pixels src = read(original);
                if (role == Role.HOST && star == null) {
                    try { star = read(STAR); }
                    catch (Throwable t) { log.warn("Multiplayer: vanilla host star unavailable; using fallback star", t); }
                }
                int[] base = PortraitBadgeCompositor.resize(src.data, src.width, src.height);
                int[] composite = PortraitBadgeCompositor.compose(base, 128, 128, role,
                        star == null ? null : star.data, star == null ? 0 : star.width, star == null ? 0 : star.height);
                id = GL11.glGenTextures();
                if (id == 0) throw new IllegalStateException("Could not allocate portrait texture");
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_CLAMP);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_CLAMP);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, 128, 128, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buffer(composite));

                Object texture = constructor.invoke(GL11.GL_TEXTURE_2D, id, key);
                setTextureWidth.invoke(texture, 128);
                setTextureHeight.invoke(texture, 128);
                setWidth.invoke(texture, 128);
                setHeight.invoke(texture, 128);
                setStoreId.invoke(texture, key);
                cache.put(key, texture);
                live.put(key, new Resource(id, texture, base));
                renderThread = Thread.currentThread();
                id = 0;
            } catch (Throwable t) {
                log.warn("Multiplayer: could not create portrait badge for " + original, t);
                MpTestMode.onCaughtError("portrait-badge", t);
                throw t;
            } finally {
                if (id != 0) GL11.glDeleteTextures(id);
                if (store != null) {
                    restorePixelStore(store);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, previous);
                }
            }
        }

        private Pixels read(String path) throws Throwable {
            SettingsAPI settings = Global.getSettings();
            if (settings == null) throw new IllegalStateException("Game settings unavailable");
            settings.loadTexture(path);
            SpriteAPI sprite = settings.getSprite(path);
            if (sprite == null) throw new IllegalStateException("Sprite unavailable: " + path);
            sprite.bindTexture();
            int id = sprite.getTextureId();
            if (id <= 0) throw new IllegalStateException("Texture unavailable: " + path);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            int tw = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
            int th = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
            if (tw <= 0 || th <= 0 || tw > 4096 || th > 4096) throw new IllegalStateException("Invalid texture size: " + path);

            int x0 = Math.max(0, Math.min(tw - 1, Math.round(sprite.getTexX() * tw)));
            int y0 = Math.max(0, Math.min(th - 1, Math.round(sprite.getTexY() * th)));
            int w = Math.max(1, Math.min(tw - x0, Math.round(sprite.getTexWidth() * tw)));
            int h = Math.max(1, Math.min(th - y0, Math.round(sprite.getTexHeight() * th)));

            ByteBuffer bytes = BufferUtils.createByteBuffer(tw * th * 4);
            GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, bytes);
            int[] out = new int[w * h];
            // Vanilla uploads image rows bottom-up.
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int i = ((y0 + h - 1 - y) * tw + x0 + x) * 4;
                    int r = bytes.get(i) & 255;
                    int g = bytes.get(i + 1) & 255;
                    int b = bytes.get(i + 2) & 255;
                    int a = bytes.get(i + 3) & 255;
                    out[y * w + x] = (a << 24) | (r << 16) | (g << 8) | b;
                }
            }
            return new Pixels(out, w, h);
        }

        public synchronized void retire(String key) {
            Resource r = live.remove(key);
            if (r == null) return;
            if (cache != null && cache.get(key) == r.texture) cache.remove(key);
            if (onRenderThread()) restoreAndRetire(r);
            else pending.add(r);
        }

        private void restoreAndRetire(Resource r) {
            int previous = 0;
            int[] store = null;
            try {
                previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                store = savePixelStore();
                resetPixelStore();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, r.id);
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, 128, 128,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buffer(r.original));
            } catch (RuntimeException | LinkageError e) {
                log.warn("Multiplayer: could not restore retained portrait texture", e);
            } finally {
                if (store != null) {
                    restorePixelStore(store);
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, previous);
                }
                retired.add(r);
            }
        }

        synchronized void processPending() {
            if (!onRenderThread() || pending.isEmpty()) return;
            for (Resource r : pending) restoreAndRetire(r);
            pending.clear();
        }

        public synchronized void flushRetired() {
            if (!onRenderThread()) return;
            retired.addAll(pending);
            pending.clear();
            if (retired.isEmpty()) return;
            try {
                int previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                boolean deletedBound = false;
                for (Resource r : retired) {
                    if (r.id == previous) deletedBound = true;
                    GL11.glDeleteTextures(r.id);
                }
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, deletedBound ? 0 : previous);
                retired.clear();
            } catch (RuntimeException | LinkageError e) {
                log.warn("Multiplayer: could not delete retired portrait textures", e);
            }
        }

        private static ByteBuffer buffer(int[] pixels) {
            ByteBuffer b = BufferUtils.createByteBuffer(128 * 128 * 4);
            for (int y = 127; y >= 0; y--) {
                for (int x = 0; x < 128; x++) {
                    int p = pixels[y * 128 + x];
                    b.put((byte) (p >> 16));
                    b.put((byte) (p >> 8));
                    b.put((byte) p);
                    b.put((byte) (p >>> 24));
                }
            }
            ((java.nio.Buffer) b).flip();
            return b;
        }

        private static final int[] STORE = {
            GL11.GL_PACK_ALIGNMENT, GL11.GL_UNPACK_ALIGNMENT,
            GL11.GL_PACK_ROW_LENGTH, GL11.GL_UNPACK_ROW_LENGTH,
            GL11.GL_PACK_SKIP_ROWS, GL11.GL_UNPACK_SKIP_ROWS,
            GL11.GL_PACK_SKIP_PIXELS, GL11.GL_UNPACK_SKIP_PIXELS
        };

        private static int[] savePixelStore() {
            int[] values = new int[STORE.length];
            for (int i = 0; i < STORE.length; i++) values[i] = GL11.glGetInteger(STORE[i]);
            return values;
        }

        private static void resetPixelStore() {
            for (int i = 0; i < STORE.length; i++) GL11.glPixelStorei(STORE[i], i < 2 ? 1 : 0);
        }

        private static void restorePixelStore(int[] values) {
            for (int i = 0; i < STORE.length; i++) GL11.glPixelStorei(STORE[i], values[i]);
        }
    }
}
