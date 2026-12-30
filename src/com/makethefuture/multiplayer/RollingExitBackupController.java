package com.makethefuture.multiplayer;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.log4j.Logger;

import com.fs.starfarer.api.GameState;
import com.fs.starfarer.api.Global;
import com.fs.starfarer.api.campaign.CampaignFleetAPI;
import com.fs.starfarer.api.campaign.CampaignUIAPI;
import com.fs.starfarer.api.campaign.SectorAPI;

/**
 * 5-slot rolling local exit backup saves (M7.1, Stellaris dropout model).
 *
 * Dual triggers:
 *  1. Right when a Host disconnect (30s timeout) or Host session-ended event returns a Guest
 *     to single-player on the campaign map.
 *  2. On graceful campaign-map exit from an active multiplayer session.
 *
 * Writes clean local fallback snapshots through {@link ControllerLifecycle#beforeSaveAll} into
 * {@code saves/mp_exit_backups/} using atomic temp-folder writes and 5-slot rotation (pruning
 * oldest slots beyond {@link #MAX_SLOTS}). Strictly skips mid-combat exits, dialogue/partial UI
 * states, and incomplete save downloads.
 *
 * Uses only {@code java.lang.invoke.MethodHandles} for filesystem and Starsector save-engine
 * calls so it complies with Starsector's mod sandbox (zero {@code java.io.File},
 * {@code java.nio.file.*}, or {@code java.lang.reflect.*} imports).
 */
public final class RollingExitBackupController {
    private static final Logger log = Global.getLogger(RollingExitBackupController.class);
    private static final RollingExitBackupController INSTANCE = new RollingExitBackupController();

    public static RollingExitBackupController get() { return INSTANCE; }

    public static final int MAX_SLOTS = 5;
    public static final String BACKUP_FOLDER_NAME = "mp_exit_backups";
    public static final String TEMP_PREFIX = ".tmp_";
    public static final String SLOT_PREFIX = "mp_fallback_";
    public static final String METADATA_FILENAME = "fallback_backup_info.json";
    public static final String FALLBACK_LABEL_PREFIX = "[Local Fallback Backup]";
    public static final String FALLBACK_DISCLAIMER =
            "Local fallback backup — not a canonical shared campaign save. "
            + "You can reload this save solo or re-host from it if the original Host is unreachable.";

    public enum Trigger {
        HOST_DISCONNECT_TIMEOUT("Host disconnect"),
        HOST_SESSION_ENDED("Host session ended"),
        GRACEFUL_EXIT("Session exit");

        public final String label;
        Trigger(String label) { this.label = label; }
    }

    public enum SkipReason {
        NONE,
        NO_ACTIVE_SESSION,
        NOT_ON_CAMPAIGN_MAP,
        MID_COMBAT,
        DIALOG_OR_PARTIAL_STATE,
        INCOMPLETE_SAVE_DOWNLOAD,
        ALREADY_CAPTURED
    }

    /** Immutable snapshot of game and session eligibility state. */
    public static final class Context {
        public final boolean activeMultiplayerSession;
        public final boolean onCampaignMap;
        public final boolean inCombat;
        public final boolean inDialogOrPartialState;
        public final boolean saveDownloadIncomplete;
        public final String role;
        public final String characterName;
        public final String locationName;
        public final long timestampMs;

        public Context(boolean activeMultiplayerSession, boolean onCampaignMap, boolean inCombat,
                       boolean inDialogOrPartialState, boolean saveDownloadIncomplete,
                       String role, String characterName, String locationName, long timestampMs) {
            this.activeMultiplayerSession = activeMultiplayerSession;
            this.onCampaignMap = onCampaignMap;
            this.inCombat = inCombat;
            this.inDialogOrPartialState = inDialogOrPartialState;
            this.saveDownloadIncomplete = saveDownloadIncomplete;
            this.role = role == null ? "" : role;
            this.characterName = characterName == null ? "" : characterName;
            this.locationName = locationName == null ? "" : locationName;
            this.timestampMs = timestampMs;
        }
    }

    /** Outcome of a backup capture attempt. */
    public static final class Result {
        public final boolean created;
        public final SkipReason skipReason;
        public final String slotName;
        public final String label;
        public final String error;

        private Result(boolean created, SkipReason skipReason, String slotName, String label, String error) {
            this.created = created;
            this.skipReason = skipReason;
            this.slotName = slotName;
            this.label = label;
            this.error = error;
        }

        public static Result created(String slotName, String label) {
            return new Result(true, SkipReason.NONE, slotName, label, null);
        }

        public static Result skipped(SkipReason reason) {
            return new Result(false, reason, null, null, null);
        }

        public static Result failed(String error) {
            return new Result(false, SkipReason.NONE, null, null, error == null ? "Backup write failed" : error);
        }
    }

    /** Pre/post save cleanup hooks (defaults to ControllerLifecycle.beforeSaveAll / afterSaveAll). */
    public interface CleanupHooks {
        void beforeSave(SectorAPI sector);
        void afterSave();
    }

    /** Pluggable writer that populates a temp directory with snapshot files. */
    public interface TempWriter {
        void write(String tempFullDir, String saveDesc, String metadataJson) throws Exception;
    }

    /** Storage abstraction supporting atomic temp-folder writes and 5-slot rotation. */
    public interface SnapshotStore {
        void writeSnapshotToTemp(String tempRelDir, String saveDesc, String metadataJson) throws Exception;
        boolean isTempSnapshotValid(String tempRelDir);
        void atomicPromoteTemp(String tempRelDir, String finalRelDir) throws Exception;
        void deleteDirectoryQuietly(String relDir);
        List<String> listCommittedSlots();
    }

    /** Optional context override for headless unit tests. */
    public interface ContextProvider {
        Context build(SectorAPI sector, Trigger trigger);
    }

    private static final CleanupHooks DEFAULT_CLEANUP_HOOKS = new CleanupHooks() {
        @Override public void beforeSave(SectorAPI sector) { ControllerLifecycle.beforeSaveAll(sector); }
        @Override public void afterSave() { ControllerLifecycle.afterSaveAll(); }
    };

    private final AtomicLong seq = new AtomicLong(0L);
    private volatile SnapshotStore customStore = null;
    private volatile CleanupHooks customCleanupHooks = null;
    private volatile ContextProvider customContextProvider = null;
    private volatile Result lastResult = null;
    private boolean gracefulExitCaptured = false;

    private RollingExitBackupController() {}

    /** Resets per-campaign state on game load. */
    public synchronized void reset() {
        gracefulExitCaptured = false;
        lastResult = null;
    }

    /** Test hook: inject custom store and cleanup hooks. */
    public void setHooksForTests(SnapshotStore store, CleanupHooks hooks) {
        this.customStore = store;
        this.customCleanupHooks = hooks;
    }

    /** Test hook: inject deterministic context provider for headless trigger tests. */
    public void setContextProviderForTests(ContextProvider provider) {
        this.customContextProvider = provider;
    }

    /** Test hook: restore production defaults. */
    public synchronized void clearTestHooks() {
        this.customStore = null;
        this.customCleanupHooks = null;
        this.customContextProvider = null;
        this.gracefulExitCaptured = false;
        this.lastResult = null;
    }

    public Result getLastResult() { return lastResult; }

    /** Pure: evaluates strict skip conditions in deterministic order. */
    public static SkipReason evaluateSkipReason(Context ctx) {
        if (ctx == null || !ctx.activeMultiplayerSession) return SkipReason.NO_ACTIVE_SESSION;
        if (ctx.inCombat) return SkipReason.MID_COMBAT;
        if (!ctx.onCampaignMap) return SkipReason.NOT_ON_CAMPAIGN_MAP;
        if (ctx.saveDownloadIncomplete) return SkipReason.INCOMPLETE_SAVE_DOWNLOAD;
        if (ctx.inDialogOrPartialState) return SkipReason.DIALOG_OR_PARTIAL_STATE;
        return SkipReason.NONE;
    }

    /** Trigger 1: Host disconnect (30s timeout) or Host session-ended returning Guest to single-player. */
    public Result triggerOnHostDisconnect(SectorAPI sector, boolean sessionEnded) {
        Trigger trigger = sessionEnded ? Trigger.HOST_SESSION_ENDED : Trigger.HOST_DISCONNECT_TIMEOUT;
        Context ctx = resolveContext(sector, trigger, true);
        Result res = captureBackup(sector, trigger, ctx);
        lastResult = res;
        return res;
    }

    /** Trigger 2: Graceful campaign-map exit from an active multiplayer session (deduplicated per exit). */
    public Result triggerOnGracefulExitIfNeeded(SectorAPI sector) {
        synchronized (this) {
            if (gracefulExitCaptured) {
                Result r = Result.skipped(SkipReason.ALREADY_CAPTURED);
                lastResult = r;
                return r;
            }
        }
        Context ctx = resolveContext(sector, Trigger.GRACEFUL_EXIT, false);
        Result res = captureBackup(sector, Trigger.GRACEFUL_EXIT, ctx);
        synchronized (this) {
            if (res.created) gracefulExitCaptured = true;
        }
        lastResult = res;
        return res;
    }

    /**
     * Core atomic 5-slot rolling backup capture:
     *  1. Evaluates strict skip conditions (mid-combat, dialogue/partial state, incomplete download, etc.).
     *  2. Runs {@link ControllerLifecycle#beforeSaveAll} cleanup hooks.
     *  3. Writes snapshot + fallback metadata into an isolated {@code .tmp_*} directory.
     *  4. Validates the temp directory, atomically promotes it to the final slot name, and prunes
     *     oldest committed slots beyond {@link #MAX_SLOTS}.
     *  5. On any failure, deletes the temp folder and leaves all existing slots untouched.
     *  6. Always runs {@link ControllerLifecycle#afterSaveAll} in {@code finally}.
     */
    public synchronized Result captureBackup(SectorAPI sector, Trigger trigger, Context ctx) {
        SkipReason skip = evaluateSkipReason(ctx);
        if (skip != SkipReason.NONE) {
            log.info("Multiplayer: exit backup skipped | trigger=" + trigger + " reason=" + skip);
            Result r = Result.skipped(skip);
            lastResult = r;
            return r;
        }

        SnapshotStore store = activeStore();
        CleanupHooks hooks = activeCleanupHooks();
        long id = seq.incrementAndGet();
        String slotName = formatSlotName(ctx.timestampMs, id);
        String tempName = TEMP_PREFIX + ctx.timestampMs + "_" + id;
        String tempRelDir = BACKUP_FOLDER_NAME + "/" + tempName;
        String finalRelDir = BACKUP_FOLDER_NAME + "/" + slotName;

        String saveDesc = buildFallbackSaveDesc(trigger, ctx);
        String metadataJson = buildFallbackMetadataJson(trigger, ctx, slotName, saveDesc);

        hooks.beforeSave(sector);
        try {
            store.writeSnapshotToTemp(tempRelDir, saveDesc, metadataJson);
            if (!store.isTempSnapshotValid(tempRelDir)) {
                throw new IllegalStateException("Temp backup snapshot missing required save files");
            }
            store.atomicPromoteTemp(tempRelDir, finalRelDir);
            pruneExcessSlots(store);
            log.info("Multiplayer: created local fallback backup | trigger=" + trigger + " slot=" + slotName);
            Result ok = Result.created(slotName, saveDesc);
            lastResult = ok;
            return ok;
        } catch (Throwable t) {
            store.deleteDirectoryQuietly(tempRelDir);
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            log.warn("Multiplayer: local fallback backup failed (existing slots preserved) | trigger="
                    + trigger + " error=" + msg, t);
            Result fail = Result.failed(msg);
            lastResult = fail;
            return fail;
        } finally {
            try {
                hooks.afterSave();
            } catch (RuntimeException e) {
                log.warn("Multiplayer: afterSave cleanup warning after exit backup: " + e);
            }
        }
    }

    private static void pruneExcessSlots(SnapshotStore store) {
        List<String> slots = new ArrayList<String>(store.listCommittedSlots());
        Collections.sort(slots);
        int excess = slots.size() - MAX_SLOTS;
        for (int i = 0; i < excess; i++) {
            String oldest = slots.get(i);
            store.deleteDirectoryQuietly(BACKUP_FOLDER_NAME + "/" + oldest);
            log.info("Multiplayer: pruned oldest exit backup slot " + oldest);
        }
    }

    /** Formats a lexicographically sortable slot folder name. */
    public static String formatSlotName(long timestampMs, long sequence) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        String stamp = fmt.format(new Date(Math.max(0L, timestampMs)));
        String seqStr = String.format(Locale.US, "%04d", Math.max(0L, sequence) % 10000L);
        return SLOT_PREFIX + stamp + "_" + seqStr;
    }

    /** Plain-English save description clearly labeling the snapshot as a local fallback backup. */
    public static String buildFallbackSaveDesc(Trigger trigger, Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append(FALLBACK_LABEL_PREFIX).append(' ');
        sb.append(trigger == null ? "Session exit" : trigger.label);
        if (ctx != null && ctx.locationName != null && !ctx.locationName.trim().isEmpty()) {
            sb.append(" — ").append(ctx.locationName.trim());
        }
        sb.append(" (local fallback, not canonical shared save)");
        return sb.toString();
    }

    /** Metadata JSON written alongside the snapshot inside each rolling backup slot. */
    public static String buildFallbackMetadataJson(Trigger trigger, Context ctx, String slotName, String saveDesc) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"backupType\": \"local_fallback_backup\",\n");
        sb.append("  \"canonicalSharedSave\": false,\n");
        sb.append("  \"slotName\": \"").append(jsonEsc(slotName)).append("\",\n");
        sb.append("  \"label\": \"").append(jsonEsc(saveDesc)).append("\",\n");
        sb.append("  \"trigger\": \"").append(jsonEsc(trigger == null ? "" : trigger.name())).append("\",\n");
        sb.append("  \"role\": \"").append(jsonEsc(ctx == null ? "" : ctx.role)).append("\",\n");
        sb.append("  \"characterName\": \"").append(jsonEsc(ctx == null ? "" : ctx.characterName)).append("\",\n");
        sb.append("  \"locationName\": \"").append(jsonEsc(ctx == null ? "" : ctx.locationName)).append("\",\n");
        sb.append("  \"timestampMs\": ").append(ctx == null ? 0L : ctx.timestampMs).append(",\n");
        sb.append("  \"disclaimer\": \"").append(jsonEsc(FALLBACK_DISCLAIMER)).append("\"\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static String jsonEsc(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') out.append("\\\\");
            else if (c == '"') out.append("\\\"");
            else if (c == '\n') out.append("\\n");
            else if (c == '\r') out.append("\\r");
            else if (c == '\t') out.append("\\t");
            else out.append(c);
        }
        return out.toString();
    }

    private Context resolveContext(SectorAPI sector, Trigger trigger, boolean forceActiveSession) {
        ContextProvider provider = customContextProvider;
        if (provider != null) return provider.build(sector, trigger);
        return detectLiveContext(sector, forceActiveSession);
    }

    private static Context detectLiveContext(SectorAPI sector, boolean forceActiveSession) {
        MultiplayerSession session = MultiplayerSession.get();
        boolean active = forceActiveSession
                || session.wasInCampaignSession()
                || session.isLinked()
                || session.isWanted()
                || session.getState() != MultiplayerSession.State.OFF;
        boolean downloadIncomplete = session.isSaveDownloadInProgress();
        String role = session.isHostSide() ? "Host" : "Guest";

        GameState gs = null;
        try { gs = Global.getCurrentState(); } catch (RuntimeException ignored) {}
        boolean inCombat = (gs == GameState.COMBAT);
        boolean onCampaignMap = (gs == GameState.CAMPAIGN) && (sector != null);

        boolean dialogOrPartial = false;
        String charName = "";
        String locName = "";
        if (sector != null) {
            try {
                if (sector.isInNewGameAdvance()) dialogOrPartial = true;
            } catch (RuntimeException ignored) {}
            try {
                CampaignUIAPI ui = sector.getCampaignUI();
                if (ui != null) {
                    if (ui.isShowingDialog() || ui.getCurrentInteractionDialog() != null
                            || ui.getCurrentCoreTab() != null) {
                        dialogOrPartial = true;
                    }
                }
            } catch (RuntimeException ignored) {}
            try {
                if (sector.getPlayerPerson() != null && sector.getPlayerPerson().getNameString() != null) {
                    charName = sector.getPlayerPerson().getNameString();
                }
            } catch (RuntimeException ignored) {}
            try {
                CampaignFleetAPI pf = sector.getPlayerFleet();
                if (pf != null && pf.getContainingLocation() != null
                        && pf.getContainingLocation().getName() != null) {
                    locName = pf.getContainingLocation().getName();
                }
            } catch (RuntimeException ignored) {}
        }

        return new Context(active, onCampaignMap, inCombat, dialogOrPartial, downloadIncomplete,
                role, charName, locName, System.currentTimeMillis());
    }

    private CleanupHooks activeCleanupHooks() {
        CleanupHooks h = customCleanupHooks;
        return h != null ? h : DEFAULT_CLEANUP_HOOKS;
    }

    private SnapshotStore activeStore() {
        SnapshotStore s = customStore;
        if (s != null) return s;
        String savesDir = StarsectorSaveBridge.resolveSavesDir();
        return createDirectoryStore(savesDir, StarsectorSaveBridge.VANILLA_TEMP_WRITER);
    }

    /**
     * Creates a real filesystem-backed {@link SnapshotStore} rooted at {@code savesRootDir}
     * using sandbox-safe {@code MethodHandles} file operations.
     */
    public static SnapshotStore createDirectoryStore(final String savesRootDir, final TempWriter writer) {
        return new DirectorySnapshotStore(savesRootDir, writer);
    }

    // ------------------------------------------------------------------ Filesystem store (MethodHandles only)

    private static final class DirectorySnapshotStore implements SnapshotStore {
        private final String savesRootDir;
        private final TempWriter writer;

        DirectorySnapshotStore(String savesRootDir, TempWriter writer) {
            this.savesRootDir = trimTrailingSlash(savesRootDir);
            this.writer = writer;
        }

        private String fullPath(String relDir) {
            if (savesRootDir == null || savesRootDir.isEmpty()) {
                throw new IllegalStateException("Starsector saves directory could not be resolved");
            }
            return savesRootDir + "/" + relDir;
        }

        @Override
        public void writeSnapshotToTemp(String tempRelDir, String saveDesc, String metadataJson) throws Exception {
            String backupRoot = fullPath(BACKUP_FOLDER_NAME);
            MethodHandleFileOps.mkdirs(backupRoot);
            String tempFull = fullPath(tempRelDir);
            writer.write(tempFull, saveDesc, metadataJson);
            // Ensure metadata file is present even if writer only wrote Starsector XMLs
            String metaFull = tempFull + "/" + METADATA_FILENAME;
            if (!MethodHandleFileOps.isNonEmptyFile(metaFull)) {
                MethodHandleFileOps.writeUtf8(metaFull, metadataJson);
            }
        }

        @Override
        public boolean isTempSnapshotValid(String tempRelDir) {
            String tempFull = fullPath(tempRelDir);
            boolean hasCampaign = MethodHandleFileOps.isNonEmptyFile(tempFull + "/campaign.xml");
            boolean hasDescriptor = MethodHandleFileOps.isNonEmptyFile(tempFull + "/descriptor.xml");
            boolean hasMeta = MethodHandleFileOps.isNonEmptyFile(tempFull + "/" + METADATA_FILENAME);
            return hasCampaign && hasDescriptor && hasMeta;
        }

        @Override
        public void atomicPromoteTemp(String tempRelDir, String finalRelDir) throws Exception {
            MethodHandleFileOps.atomicMoveDir(fullPath(tempRelDir), fullPath(finalRelDir));
        }

        @Override
        public void deleteDirectoryQuietly(String relDir) {
            try {
                MethodHandleFileOps.deleteTree(fullPath(relDir));
            } catch (Throwable ignored) {}
        }

        @Override
        public List<String> listCommittedSlots() {
            String backupRoot = fullPath(BACKUP_FOLDER_NAME);
            List<String> dirs = MethodHandleFileOps.listSubdirNames(backupRoot);
            List<String> committed = new ArrayList<String>();
            for (String d : dirs) {
                if (d != null && d.startsWith(SLOT_PREFIX) && !d.startsWith(TEMP_PREFIX)) {
                    committed.add(d);
                }
            }
            Collections.sort(committed);
            return committed;
        }
    }

    private static String trimTrailingSlash(String p) {
        if (p == null) return "";
        String s = p.trim();
        while (s.endsWith("/") || s.endsWith("\\")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    // ------------------------------------------------------------------ Sandbox-safe MethodHandles File Ops

    private static final class MethodHandleFileOps {
        private static final java.nio.file.attribute.FileAttribute<?>[] NO_ATTRS =
                new java.nio.file.attribute.FileAttribute<?>[0];

        private static java.nio.file.spi.FileSystemProvider provider() {
            for (java.nio.file.spi.FileSystemProvider q : java.nio.file.spi.FileSystemProvider.installedProviders()) {
                if ("file".equals(q.getScheme())) return q;
            }
            throw new IllegalStateException("default file system provider unavailable");
        }

        private static java.nio.file.Path path(String p) {
            return java.nio.file.Paths.get(p);
        }

        private static boolean exists(java.nio.file.Path p) {
            try {
                provider().checkAccess(p);
                return true;
            } catch (java.io.IOException e) {
                return false;
            }
        }

        private static java.nio.file.attribute.BasicFileAttributes attrs(java.nio.file.Path p) throws java.io.IOException {
            return provider().readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class);
        }

        static void mkdirs(String dir) throws Exception {
            try {
                java.nio.file.Path target = path(dir).toAbsolutePath();
                java.util.List<java.nio.file.Path> missing = new ArrayList<java.nio.file.Path>();
                for (java.nio.file.Path p = target; p != null && !exists(p); p = p.getParent()) {
                    missing.add(p);
                }
                for (int i = missing.size() - 1; i >= 0; i--) {
                    java.nio.file.Path p = missing.get(i);
                    try {
                        provider().createDirectory(p, NO_ATTRS);
                    } catch (java.io.IOException e) {
                        if (!exists(p)) throw e;
                    }
                }
                if (!attrs(target).isDirectory()) {
                    throw new java.io.IOException("not a directory: " + dir);
                }
            } catch (Throwable t) {
                throw new IllegalStateException("mkdirs failed for " + dir, t);
            }
        }

        static void writeUtf8(String path, String content) throws Exception {
            java.nio.channels.FileChannel ch = null;
            try {
                java.util.Set<java.nio.file.OpenOption> opts = new java.util.HashSet<java.nio.file.OpenOption>();
                opts.add(java.nio.file.StandardOpenOption.CREATE);
                opts.add(java.nio.file.StandardOpenOption.WRITE);
                opts.add(java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
                ch = provider().newFileChannel(path(path), opts, NO_ATTRS);
                java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(content.getBytes(StandardCharsets.UTF_8));
                while (buf.hasRemaining()) ch.write(buf);
            } catch (Throwable t) {
                throw new IllegalStateException("writeUtf8 failed for " + path, t);
            } finally {
                if (ch != null) {
                    try { ch.close(); } catch (java.io.IOException ignored) {}
                }
            }
        }

        static boolean isNonEmptyFile(String path) {
            try {
                java.nio.file.attribute.BasicFileAttributes a = attrs(path(path));
                return a.isRegularFile() && a.size() > 0L;
            } catch (Throwable t) {
                return false;
            }
        }

        static void atomicMoveDir(String srcDir, String dstDir) throws Exception {
            try {
                java.nio.file.Path src = path(srcDir);
                java.nio.file.Path dst = path(dstDir);
                try {
                    provider().move(src, dst, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (Exception atomicErr) {
                    provider().move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Throwable t) {
                throw new IllegalStateException("atomicMoveDir failed: " + srcDir + " -> " + dstDir, t);
            }
        }

        private static List<java.nio.file.Path> children(java.nio.file.Path dir) throws java.io.IOException {
            List<java.nio.file.Path> out = new ArrayList<java.nio.file.Path>();
            java.nio.file.DirectoryStream<java.nio.file.Path> ds = provider().newDirectoryStream(dir,
                    new java.nio.file.DirectoryStream.Filter<java.nio.file.Path>() {
                        @Override public boolean accept(java.nio.file.Path entry) { return true; }
                    });
            try {
                for (java.nio.file.Path c : ds) out.add(c);
            } finally {
                ds.close();
            }
            return out;
        }

        static List<String> listSubdirNames(String parentDir) {
            List<String> out = new ArrayList<String>();
            try {
                java.nio.file.Path parent = path(parentDir);
                if (!exists(parent) || !attrs(parent).isDirectory()) return out;
                for (java.nio.file.Path child : children(parent)) {
                    try {
                        if (attrs(child).isDirectory() && child.getFileName() != null) {
                            out.add(child.getFileName().toString());
                        }
                    } catch (java.io.IOException ignored) {}
                }
            } catch (Throwable ignored) {}
            return out;
        }

        static void deleteTree(String rootDir) throws Throwable {
            deleteRecursive(path(rootDir));
        }

        private static void deleteRecursive(java.nio.file.Path p) throws Throwable {
            if (!exists(p)) return;
            boolean dir = false;
            try {
                dir = provider().readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS).isDirectory();
            } catch (java.io.IOException ignored) {}
            if (dir) {
                for (java.nio.file.Path child : children(p)) {
                    deleteRecursive(child);
                }
            }
            provider().delete(p);
        }
    }

    // ------------------------------------------------------------------ Starsector Save Bridge (MethodHandles only)

    private static final class StarsectorSaveBridge {
        private static final String SESSION_CAMPAIGN_STATE_KEY = "campaign state in session";
        private static boolean resolved = false;
        /** The public campaign API does not expose the engine's save destination state; this handle obtains CampaignEngine to redirect backup saves. */
        private static MethodHandle mhEngineInstance;
        /** The public campaign API does not expose the current save directory name; this handle preserves it so the original destination can be restored. */
        private static MethodHandle mhGetSaveDirName;
        /** The public campaign API cannot save into a chosen backup directory; this handle sets and later restores the engine's save directory. */
        private static MethodHandle mhSetSaveDirName;
        /** The public campaign API does not expose the engine's current save description; this handle preserves it before writing a backup. */
        private static MethodHandle mhGetSaveDesc;
        /** The public campaign API cannot label an engine save as a fallback backup; this handle sets the backup description and restores the previous one. */
        private static MethodHandle mhSetSaveDesc;
        /** The public campaign API does not expose the internal application driver; this handle obtains it to reach the session state needed for saving. */
        private static MethodHandle mhAppDriverInstance;
        /** The public campaign API does not expose the internal CampaignState required by the save engine; this handle reads the application session to find it. */
        private static MethodHandle mhGetSession;
        /** The public campaign API cannot write a complete native campaign save into a designated backup folder; this handle invokes the internal save manager. */
        private static MethodHandle mhCgmSave;
        /** The public campaign API does not expose the internal saves directory location; this handle locates the root for saving and rotating backups. */
        private static MethodHandle mhGetSavesDir;

        static final TempWriter VANILLA_TEMP_WRITER = new TempWriter() {
            @Override
            public void write(String tempFullDir, String saveDesc, String metadataJson) throws Exception {
                ensureResolved();
                if (mhEngineInstance == null || mhCgmSave == null || mhAppDriverInstance == null
                        || mhGetSession == null) {
                    throw new IllegalStateException("Starsector save engine handles unavailable");
                }
                String savesRoot = trimTrailingSlash(resolveSavesDir());
                String prefix = savesRoot + "/";
                if (!tempFullDir.startsWith(prefix)) {
                    throw new IllegalStateException("Temp backup folder is outside saves directory");
                }
                String relDir = tempFullDir.substring(prefix.length());

                Object engine;
                String origDir;
                String origDesc;
                try {
                    engine = mhEngineInstance.invoke();
                    origDir = (String) mhGetSaveDirName.invoke(engine);
                    origDesc = (String) mhGetSaveDesc.invoke(engine);
                } catch (Throwable t) {
                    throw new IllegalStateException("Failed reading CampaignEngine save state", t);
                }

                try {
                    Object driver = mhAppDriverInstance.invoke();
                    @SuppressWarnings("unchecked")
                    Map<Object, Object> session = (Map<Object, Object>) mhGetSession.invoke(driver);
                    Object campaignState = session == null ? null : session.get(SESSION_CAMPAIGN_STATE_KEY);
                    if (campaignState == null) {
                        throw new IllegalStateException("CampaignState unavailable for exit backup");
                    }

                    mhSetSaveDirName.invoke(engine, relDir);
                    mhSetSaveDesc.invoke(engine, saveDesc);
                    String err = (String) mhCgmSave.invoke(campaignState, 0L, true);
                    if (err != null) {
                        throw new IllegalStateException("Starsector save engine returned error: " + err);
                    }
                    MethodHandleFileOps.writeUtf8(tempFullDir + "/" + METADATA_FILENAME, metadataJson);
                } catch (Throwable t) {
                    if (t instanceof Exception) throw (Exception) t;
                    throw new IllegalStateException("Starsector save engine failed", t);
                } finally {
                    boolean dirRestored = restoreSaveField(mhSetSaveDirName, engine, origDir, "save directory");
                    boolean descRestored = restoreSaveField(mhSetSaveDesc, engine, origDesc, "save description");
                    if (!dirRestored || !descRestored) {
                        throw new IllegalStateException("Failed restoring CampaignEngine save state after exit backup");
                    }
                }
            }
        };

        /** The public campaign API cannot restore the engine's save destination or description after a redirected backup; this retries the internal setter. */
        private static boolean restoreSaveField(MethodHandle setter, Object engine, String value, String field) {
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    setter.invoke(engine, value);
                    return true;
                } catch (Throwable t) {
                    if (t instanceof VirtualMachineError) throw (VirtualMachineError) t;
                    log.warn("Multiplayer: could not restore original " + field + " after exit backup | attempt="
                            + attempt + " error=" + t);
                }
            }
            return false;
        }

        private static synchronized void ensureResolved() {
            if (resolved) return;
            resolved = true;
            // The public campaign API cannot control native save destinations; public MethodHandles resolve the internal save engine without private reflection.
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            try {
                Class<?> engineCls = Class.forName("com.fs.starfarer.campaign.CampaignEngine");
                Class<?> appDriverCls = Class.forName("com.fs.state.AppDriver");
                Class<?> cgmCls = Class.forName("com.fs.starfarer.campaign.save.CampaignGameManager");

                // The public campaign API does not expose the engine's save destination state; this handle obtains CampaignEngine to redirect backup saves.
                mhEngineInstance = lookup.findStatic(engineCls, "getInstance", MethodType.methodType(engineCls));
                // The public campaign API does not expose the current save directory name; this handle preserves it so the original destination can be restored.
                mhGetSaveDirName = lookup.findVirtual(engineCls, "getSaveDirName", MethodType.methodType(String.class));
                // The public campaign API cannot save into a chosen backup directory; this handle sets and later restores the engine's save directory.
                mhSetSaveDirName = lookup.findVirtual(engineCls, "setSaveDirName", MethodType.methodType(void.class, String.class));
                // The public campaign API does not expose the engine's current save description; this handle preserves it before writing a backup.
                mhGetSaveDesc = lookup.findVirtual(engineCls, "getSaveDesc", MethodType.methodType(String.class));
                // The public campaign API cannot label an engine save as a fallback backup; this handle sets the backup description and restores the previous one.
                mhSetSaveDesc = lookup.findVirtual(engineCls, "setSaveDesc", MethodType.methodType(void.class, String.class));
                // The public campaign API does not expose the internal application driver; this handle obtains it to reach the session state needed for saving.
                mhAppDriverInstance = lookup.findStatic(appDriverCls, "getInstance", MethodType.methodType(appDriverCls));
                // The public campaign API does not expose the internal CampaignState required by the save engine; this handle reads the application session to find it.
                mhGetSession = lookup.findVirtual(appDriverCls, "getSession", MethodType.methodType(Map.class));
                mhCgmSave = GameDiscovery.saveGame(cgmCls);
            } catch (Throwable t) {
                log.warn("Multiplayer: StarsectorSaveBridge resolution partial/unavailable: " + t);
            }
            try {
                Class<?> settingsCls = Class.forName("com.fs.starfarer.settings.StarfarerSettings");
                mhGetSavesDir = GameDiscovery.savesDirectory(settingsCls);
            } catch (Throwable ignored) {}
        }

        static String resolveSavesDir() {
            ensureResolved();
            try {
                if (mhGetSavesDir != null) {
                    String s = (String) mhGetSavesDir.invoke();
                    if (s != null && !s.trim().isEmpty()) return s.trim();
                }
            } catch (Throwable ignored) {}
            String prop = System.getProperty("com.fs.starfarer.settings.paths.saves");
            return prop == null ? "" : prop.trim();
        }
    }
}
