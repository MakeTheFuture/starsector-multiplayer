package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.io.IOException;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.InputStream;
import java.util.Iterator;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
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
import com.makethefuture.multiplayer.PortraitBadgeCompositor.Role;
import com.makethefuture.multiplayer.net.RiderProtocol;

/**
 * Runtime-only human captain badges. Starsector 0.98.5a-RC10 resolves every portrait path
 * through the texture manager's map, so registering a separate Texture there reaches all
 * vanilla screens without writing files or changing shared vanilla textures.
 */
public final class HumanPortraitBadgeController {
    private static final Logger log = Logger.getLogger(HumanPortraitBadgeController.class);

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
                    : session.isLocalSpectator() ? new Desired("local:" + session.localPeerId(), Role.SPECTATOR)
                    : localRider ? new Desired(localRiderOwner(session), Role.RIDER)
                    : new Desired("local:" + session.localPeerId(), independentRole(sector.getPlayerFleet()));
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
                    Role peerRole = isHost ? Role.HOST
                            : rp.spectator ? Role.SPECTATOR
                            : RiderProtocol.isRiderPeer(rp.riderOf) ? Role.RIDER
                            : PortraitBadgeCompositor.independentRole(rp.ships >= 0 ? rp.ships : shipCount(f));
                    put(desired, order, commander, new Desired(isHost ? "host" : "peer:" + rp.id, peerRole));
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

    private static int shipCount(CampaignFleetAPI fleet) {
        return fleet != null && fleet.getFleetData() != null ? fleet.getFleetData().getNumMembers() : -1;
    }

    private static Role independentRole(CampaignFleetAPI fleet) {
        return PortraitBadgeCompositor.independentRole(shipCount(fleet));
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
        /** Vanilla API cannot register a runtime-generated portrait texture; these handles build and initialize an internal texture from in-memory pixels. */
        private MethodHandle constructor, setWidth, setHeight, setTextureWidth, setTextureHeight, setStoreId;
        private final Map<Role, Pixels> roleIcons = new java.util.EnumMap<Role, Pixels>(Role.class);

        @SuppressWarnings("unchecked")
        private void init() throws Throwable {
            if (cache != null) return;
            ClassLoader loader = HumanPortraitBadgeController.class.getClassLoader();
            // Vanilla API cannot register generated portrait textures; public MethodHandles access the internal Texture class to avoid writing badge image files.
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> texture = Class.forName("com.fs.graphics.Texture", true, loader);
            // Vanilla API cannot create a portrait texture from generated pixels; this constructs an internal Texture wrapping the composed badge image.
            constructor = lookup.findConstructor(texture, MethodType.methodType(void.class, int.class, int.class, String.class));
            MethodType intSetter = MethodType.methodType(void.class, int.class);
            // Vanilla API cannot set the logical width of a generated portrait texture; this sets the internal texture's displayed image width.
            setWidth = lookup.findVirtual(texture, "setWidth", intSetter);
            // Vanilla API cannot set the logical height of a generated portrait texture; this sets the internal texture's displayed image height.
            setHeight = lookup.findVirtual(texture, "setHeight", intSetter);
            // Vanilla API cannot generate portrait textures at runtime; this records the internal texture storage width for the generated badge image.
            setTextureWidth = lookup.findVirtual(texture, "setTextureWidth", intSetter);
            // Vanilla API cannot generate portrait textures at runtime; this records the internal texture storage height for the generated badge image.
            setTextureHeight = lookup.findVirtual(texture, "setTextureHeight", intSetter);
            // Vanilla resolves portrait paths through its texture store and exposes no API for generated portraits; this assigns the generated texture its store identifier.
            setStoreId = lookup.findVirtual(texture, "setIdInTextureStore", MethodType.methodType(void.class, String.class));
            Map<Object, Object> discovered = discoverTextureCache(loader, texture);
            if (discovered == null) throw new IllegalStateException("Starsector texture cache unavailable");
            cache = discovered;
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
                Pixels src = read(original);
                Pixels icon = roleIcons.get(role);
                if (icon == null) {
                    try {
                        icon = read(role.badgePath());
                        roleIcons.put(role, icon);
                    } catch (Throwable t) {
                        log.warn("Multiplayer: " + role + " portrait badge unavailable; using fallback", t);
                    }
                }
                int[] base = PortraitBadgeCompositor.resize(src.data, src.width, src.height);
                int[] composite;
                if (icon != null) {
                    composite = PortraitBadgeCompositor.composeChip(base, 128, 128, role,
                            icon.data, icon.width, icon.height);
                } else {
                    composite = PortraitBadgeCompositor.compose(base, 128, 128,
                            role == Role.HOST ? Role.HOST : Role.RIDER, null, 0, 0);
                }
                previous = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                store = savePixelStore();
                resetPixelStore();
                id = GL11.glGenTextures();
                if (id == 0) throw new IllegalStateException("Could not allocate portrait texture");
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_CLAMP);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_CLAMP);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA, 128, 128, 0,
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

        private Pixels read(String path) throws IOException {
            SettingsAPI settings = Global.getSettings();
            if (settings == null) throw new IllegalStateException("Game settings unavailable");
            return decodePortrait(settings, path);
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

    /**
     * Decodes the original image on the CPU through the game's virtual filesystem, which resolves
     * both vanilla and modded resources. Reading textures back from the GPU can stall the next
     * upload under Mesa D3D12, so no platform uses GPU readback for portrait badges.
     */
    private static Pixels decodePortrait(SettingsAPI settings, String path) throws IOException {
        if (!PortraitBadgeRegistry.isValidPath(path)) throw new IOException("Invalid portrait path: " + path);
        InputStream opened = settings.openStream(path);
        if (opened == null) throw new IOException("Portrait stream unavailable: " + path);
        BufferedImage image = null;
        try (InputStream stream = opened;
             ImageInputStream input = ImageIO.createImageInputStream(new BufferedInputStream(stream))) {
            if (input == null) throw new IOException("Portrait stream unavailable: " + path);
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new IOException("Unsupported or empty portrait image: " + path);
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || w > 4096 || h > 4096) {
                    throw new IOException("Invalid portrait size: " + path);
                }
                image = reader.read(0);
            } finally {
                reader.dispose();
            }
        }
        if (image == null) throw new IOException("Portrait image unavailable: " + path);
        int w = image.getWidth();
        int h = image.getHeight();
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096) throw new IOException("Invalid portrait size: " + path);
        int[] out = new int[w * h];
        // BufferedImage is top-down and getRGB returns straight (non-premultiplied) ARGB.
        // buffer() flips the rows for OpenGL and writes RGBA bytes.
        image.getRGB(0, 0, w, h, out, 0, w);
        for (int i = 0; i < out.length; i++) {
            // Starsector stores fully transparent texture pixels as transparent black.
            if ((out[i] >>> 24) == 0) out[i] = 0;
        }
        return new Pixels(out, w, h);
    }

    static final class DiscoveredCacheAccessor {
        final String className;
        final String methodName;
        DiscoveredCacheAccessor(String className, String methodName) {
            this.className = className;
            this.methodName = methodName;
        }
    }

    /**
     * Dynamically discovers Starsector's obfuscated texture repository class and static Map getter
     * from the non-obfuscated com.fs.graphics.Texture bytecode constant pool. Works across Linux,
     * Windows, and macOS builds without any hardcoded obfuscated class or method names and without
     * java.lang.reflect (Starsector SecurityManager safe).
     */
    static List<DiscoveredCacheAccessor> discoverTextureCacheAccessors(ClassLoader loader) {
        List<DiscoveredCacheAccessor> out = new ArrayList<DiscoveredCacheAccessor>();
        if (loader == null) return out;
        byte[] texBytes = readClassBytes(loader, "com/fs/graphics/Texture.class");
        if (texBytes == null) return out;
        Set<String> candidates = new LinkedHashSet<String>();
        String[] texPool = parseConstantPoolUtf8(texBytes);
        if (texPool != null) {
            for (String s : texPool) {
                if (s == null || !s.startsWith("com/fs/graphics/")) continue;
                String simple = s.substring("com/fs/graphics/".length());
                if (simple.isEmpty() || simple.indexOf('/') >= 0 || simple.indexOf(';') >= 0
                        || simple.indexOf('(') >= 0 || simple.indexOf('$') >= 0) continue;
                if ("Texture".equals(simple) || "TextureLoader".equals(simple) || "Sprite".equals(simple)
                        || "LayeredRenderer".equals(simple) || "DisplayManager".equals(simple)) continue;
                candidates.add(s);
            }
        }
        for (String internalName : candidates) {
            byte[] clsBytes = readClassBytes(loader, internalName + ".class");
            if (clsBytes == null) continue;
            for (String methodName : findPublicStaticMapGetters(clsBytes)) {
                out.add(new DiscoveredCacheAccessor(internalName.replace('/', '.'), methodName));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static Map<Object, Object> discoverTextureCache(ClassLoader loader, Class<?> textureClass) throws Throwable {
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        Map<Object, Object> fallback = null;
        for (DiscoveredCacheAccessor acc : discoverTextureCacheAccessors(loader)) {
            try {
                Class<?> mgr = Class.forName(acc.className, true, loader);
                MethodHandle mh = lookup.findStatic(mgr, acc.methodName, MethodType.methodType(Map.class));
                Object res = mh.invoke();
                if (!(res instanceof Map)) continue;
                Map<Object, Object> map = (Map<Object, Object>) res;
                if (looksLikeTextureCache(map, textureClass)) {
                    log.info("Multiplayer: discovered Starsector texture cache dynamically via "
                            + acc.className + "." + acc.methodName + "()");
                    return map;
                }
                if (fallback == null) fallback = map;
            } catch (LinkageError | RuntimeException e) {
                log.debug("Multiplayer: skipped texture cache candidate " + acc.className + "." + acc.methodName
                        + ": " + e.getMessage());
            }
        }
        return fallback;
    }

    private static boolean looksLikeTextureCache(Map<?, ?> map, Class<?> textureClass) {
        if (map == null || map.isEmpty()) return false;
        int checked = 0;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            if (e.getKey() instanceof String && textureClass != null && textureClass.isInstance(e.getValue())) {
                return true;
            }
            if (++checked >= 16) break;
        }
        return false;
    }

    private static byte[] readClassBytes(ClassLoader loader, String resourcePath) {
        InputStream in = loader.getResourceAsStream(resourcePath);
        if (in == null) {
            ClassLoader ctx = Thread.currentThread().getContextClassLoader();
            if (ctx != null && ctx != loader) in = ctx.getResourceAsStream(resourcePath);
        }
        if (in == null) return null;
        try {
            byte[] out = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(out, total, out.length - total)) >= 0) {
                total += n;
                if (total == out.length) {
                    out = java.util.Arrays.copyOf(out, out.length * 2);
                }
            }
            return java.util.Arrays.copyOf(out, total);
        } catch (IOException e) {
            return null;
        } finally {
            try { in.close(); } catch (IOException ignored) {}
        }
    }

    private static String[] parseConstantPoolUtf8(byte[] b) {
        int[] endPos = new int[1];
        return parseConstantPoolUtf8(b, endPos);
    }

    private static String[] parseConstantPoolUtf8(byte[] b, int[] endPosOut) {
        if (b == null || b.length < 10) return null;
        if (u2(b, 0) != 0xCAFE || u2(b, 2) != 0xBABE) return null;
        int count = u2(b, 8);
        String[] utf8 = new String[count];
        int p = 10;
        for (int i = 1; i < count; i++) {
            if (p >= b.length) return null;
            int tag = b[p++] & 0xFF;
            switch (tag) {
                case 1: { // CONSTANT_Utf8
                    if (p + 2 > b.length) return null;
                    int len = u2(b, p);
                    p += 2;
                    if (p + len > b.length) return null;
                    utf8[i] = new String(b, p, len, java.nio.charset.StandardCharsets.UTF_8);
                    p += len;
                    break;
                }
                case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18:
                    p += 4;
                    break;
                case 5: case 6:
                    p += 8;
                    i++;
                    break;
                case 7: case 8: case 16: case 19: case 20:
                    p += 2;
                    break;
                case 15:
                    p += 3;
                    break;
                default:
                    return null;
            }
        }
        if (endPosOut != null && endPosOut.length > 0) endPosOut[0] = p;
        return utf8;
    }

    private static List<String> findPublicStaticMapGetters(byte[] b) {
        List<String> out = new ArrayList<String>();
        int[] pos = new int[1];
        String[] utf8 = parseConstantPoolUtf8(b, pos);
        if (utf8 == null) return out;
        int p = pos[0];
        if (p + 8 > b.length) return out;
        p += 6; // access_flags, this_class, super_class
        int ifaceCount = u2(b, p);
        p += 2 + ifaceCount * 2;
        if (p + 2 > b.length) return out;
        int fieldCount = u2(b, p);
        p += 2;
        for (int i = 0; i < fieldCount; i++) {
            p = skipMember(b, p);
            if (p < 0) return out;
        }
        if (p + 2 > b.length) return out;
        int methodCount = u2(b, p);
        p += 2;
        for (int i = 0; i < methodCount; i++) {
            if (p + 8 > b.length) return out;
            int flags = u2(b, p);
            int nameIdx = u2(b, p + 2);
            int descIdx = u2(b, p + 4);
            if ((flags & 0x0009) == 0x0009
                    && nameIdx > 0 && nameIdx < utf8.length
                    && descIdx > 0 && descIdx < utf8.length
                    && "()Ljava/util/Map;".equals(utf8[descIdx])) {
                String name = utf8[nameIdx];
                if (name != null && !name.isEmpty()) out.add(name);
            }
            p = skipMember(b, p);
            if (p < 0) return out;
        }
        return out;
    }

    private static int skipMember(byte[] b, int p) {
        if (p + 8 > b.length) return -1;
        int attrCount = u2(b, p + 6);
        p += 8;
        for (int i = 0; i < attrCount; i++) {
            if (p + 6 > b.length) return -1;
            int len = ((b[p + 2] & 0xFF) << 24) | ((b[p + 3] & 0xFF) << 16)
                    | ((b[p + 4] & 0xFF) << 8) | (b[p + 5] & 0xFF);
            p += 6 + len;
            if (p > b.length || len < 0) return -1;
        }
        return p;
    }

    private static int u2(byte[] b, int p) {
        return ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
    }
}
