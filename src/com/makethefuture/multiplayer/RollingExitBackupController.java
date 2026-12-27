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
        private static boolean initAttempted = false;
        private static Object atomicMoveOpt;
        private static Object replaceExistingOpt;
        private static MethodHandle mhPathOf;
        private static MethodHandle mhCreateDirs;
        private static MethodHandle mhWriteBytes;
        private static MethodHandle mhIsRegularFile;
        private static MethodHandle mhFileSize;
        private static MethodHandle mhMove;
        private static MethodHandle mhNewFile;
        private static MethodHandle mhListFiles;
        private static MethodHandle mhFileIsDir;
        private static MethodHandle mhFileGetName;
        private static MethodHandle mhFileDelete;
        private static MethodHandle mhFileExists;

        private static synchronized void ensureInit() {
            if (initAttempted) return;
            initAttempted = true;
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                Class<?> pathCls = Class.forName("java.nio.file.Path");
                Class<?> pathsCls = Class.forName("java.nio.file.Paths");
                Class<?> filesCls = Class.forName("java.nio.file.Files");
                Class<?> stdCopyCls = Class.forName("java.nio.file.StandardCopyOption");
                Class<?> fileCls = Class.forName("java.io.File");

                Class<?> linkOptArrCls = Class.forName("[Ljava.nio.file.LinkOption;");
                Class<?> openOptArrCls = Class.forName("[Ljava.nio.file.OpenOption;");
                Class<?> copyOptArrCls = Class.forName("[Ljava.nio.file.CopyOption;");
                Class<?> fileAttrArrCls = Class.forName("[Ljava.nio.file.attribute.FileAttribute;");
                Class<?> fileArrCls = Class.forName("[Ljava.io.File;");

                for (Object c : stdCopyCls.getEnumConstants()) {
                    String name = String.valueOf(c);
                    if ("ATOMIC_MOVE".equals(name)) atomicMoveOpt = c;
                    else if ("REPLACE_EXISTING".equals(name)) replaceExistingOpt = c;
                }

                // Keep varargs collectors so callers can pass 0 or 1 option without java.lang.reflect.Array
                mhPathOf = lookup.findStatic(pathsCls, "get",
                        MethodType.methodType(pathCls, String.class, String[].class));
                mhCreateDirs = lookup.findStatic(filesCls, "createDirectories",
                        MethodType.methodType(pathCls, pathCls, fileAttrArrCls));
                mhWriteBytes = lookup.findStatic(filesCls, "write",
                        MethodType.methodType(pathCls, pathCls, byte[].class, openOptArrCls));
                mhIsRegularFile = lookup.findStatic(filesCls, "isRegularFile",
                        MethodType.methodType(boolean.class, pathCls, linkOptArrCls));
                mhFileSize = lookup.findStatic(filesCls, "size",
                        MethodType.methodType(long.class, pathCls));
                mhMove = lookup.findStatic(filesCls, "move",
                        MethodType.methodType(pathCls, pathCls, pathCls, copyOptArrCls));

                mhNewFile = lookup.findConstructor(fileCls, MethodType.methodType(void.class, String.class));
                mhListFiles = lookup.findVirtual(fileCls, "listFiles", MethodType.methodType(fileArrCls));
                mhFileIsDir = lookup.findVirtual(fileCls, "isDirectory", MethodType.methodType(boolean.class));
                mhFileGetName = lookup.findVirtual(fileCls, "getName", MethodType.methodType(String.class));
                mhFileDelete = lookup.findVirtual(fileCls, "delete", MethodType.methodType(boolean.class));
                mhFileExists = lookup.findVirtual(fileCls, "exists", MethodType.methodType(boolean.class));
            } catch (Throwable t) {
                log.warn("Multiplayer: MethodHandleFileOps init failed", t);
            }
        }

        private static Object toPath(String p) throws Throwable {
            return mhPathOf.invoke(p);
        }

        static void mkdirs(String dir) throws Exception {
            ensureInit();
            try {
                mhCreateDirs.invoke(toPath(dir));
            } catch (Throwable t) {
                throw new IllegalStateException("mkdirs failed for " + dir, t);
            }
        }

        static void writeUtf8(String path, String content) throws Exception {
            ensureInit();
            try {
                mhWriteBytes.invoke(toPath(path), content.getBytes(StandardCharsets.UTF_8));
            } catch (Throwable t) {
                throw new IllegalStateException("writeUtf8 failed for " + path, t);
            }
        }

        static boolean isNonEmptyFile(String path) {
            ensureInit();
            try {
                Object p = toPath(path);
                boolean reg = (Boolean) mhIsRegularFile.invoke(p);
                if (!reg) return false;
                long sz = (Long) mhFileSize.invoke(p);
                return sz > 0L;
            } catch (Throwable t) {
                return false;
            }
        }

        static void atomicMoveDir(String srcDir, String dstDir) throws Exception {
            ensureInit();
            try {
                Object src = toPath(srcDir);
                Object dst = toPath(dstDir);
                try {
                    mhMove.invoke(src, dst, atomicMoveOpt);
                } catch (Throwable atomicErr) {
                    mhMove.invoke(src, dst, replaceExistingOpt);
                }
            } catch (Throwable t) {
                throw new IllegalStateException("atomicMoveDir failed: " + srcDir + " -> " + dstDir, t);
            }
        }

        static List<String> listSubdirNames(String parentDir) {
            ensureInit();
            List<String> out = new ArrayList<String>();
            try {
                Object f = mhNewFile.invoke(parentDir);
                if (!(Boolean) mhFileExists.invoke(f) || !(Boolean) mhFileIsDir.invoke(f)) return out;
                Object[] children = (Object[]) mhListFiles.invoke(f);
                if (children == null) return out;
                for (Object child : children) {
                    if (child != null && (Boolean) mhFileIsDir.invoke(child)) {
                        String name = (String) mhFileGetName.invoke(child);
                        if (name != null) out.add(name);
                    }
                }
            } catch (Throwable ignored) {}
            return out;
        }

        static void deleteTree(String rootDir) throws Throwable {
            ensureInit();
            Object f = mhNewFile.invoke(rootDir);
            deleteRecursive(f);
        }

        private static void deleteRecursive(Object fileObj) throws Throwable {
            if (fileObj == null || !(Boolean) mhFileExists.invoke(fileObj)) return;
            if ((Boolean) mhFileIsDir.invoke(fileObj)) {
                Object[] children = (Object[]) mhListFiles.invoke(fileObj);
                if (children != null) {
                    for (Object child : children) {
                        deleteRecursive(child);
                    }
                }
            }
            mhFileDelete.invoke(fileObj);
        }
    }

    // ------------------------------------------------------------------ Starsector Save Bridge (MethodHandles only)

    private static final class StarsectorSaveBridge {
        private static final String SESSION_CAMPAIGN_STATE_KEY = "campaign state in session";
        private static boolean resolved = false;
        private static MethodHandle mhEngineInstance;
        private static MethodHandle mhGetSaveDirName;
        private static MethodHandle mhSetSaveDirName;
        private static MethodHandle mhGetSaveDesc;
        private static MethodHandle mhSetSaveDesc;
        private static MethodHandle mhAppDriverInstance;
        private static MethodHandle mhGetSession;
        private static MethodHandle mhCgmSave;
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
                    try {
                        mhSetSaveDirName.invoke(engine, origDir);
                        mhSetSaveDesc.invoke(engine, origDesc);
                    } catch (Throwable ignored) {}
                }
            }
        };

        private static synchronized void ensureResolved() {
            if (resolved) return;
            resolved = true;
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            try {
                Class<?> engineCls = Class.forName("com.fs.starfarer.campaign.CampaignEngine");
                Class<?> engineListenerCls = Class.forName("com.fs.starfarer.campaign.CampaignEngine$o");
                Class<?> appDriverCls = Class.forName("com.fs.state.AppDriver");
                Class<?> cgmCls = Class.forName("com.fs.starfarer.campaign.save.CampaignGameManager");

                mhEngineInstance = lookup.findStatic(engineCls, "getInstance", MethodType.methodType(engineCls));
                mhGetSaveDirName = lookup.findVirtual(engineCls, "getSaveDirName", MethodType.methodType(String.class));
                mhSetSaveDirName = lookup.findVirtual(engineCls, "setSaveDirName", MethodType.methodType(void.class, String.class));
                mhGetSaveDesc = lookup.findVirtual(engineCls, "getSaveDesc", MethodType.methodType(String.class));
                mhSetSaveDesc = lookup.findVirtual(engineCls, "setSaveDesc", MethodType.methodType(void.class, String.class));
                mhAppDriverInstance = lookup.findStatic(appDriverCls, "getInstance", MethodType.methodType(appDriverCls));
                mhGetSession = lookup.findVirtual(appDriverCls, "getSession", MethodType.methodType(Map.class));
                mhCgmSave = lookup.findStatic(cgmCls, "super",
                        MethodType.methodType(String.class, engineListenerCls, long.class, boolean.class));
            } catch (Throwable t) {
                log.warn("Multiplayer: StarsectorSaveBridge resolution partial/unavailable: " + t);
            }
            try {
                Class<?> settingsCls = Class.forName("com.fs.starfarer.settings.StarfarerSettings");
                mhGetSavesDir = lookup.findStatic(settingsCls, "do.new", MethodType.methodType(String.class));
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
