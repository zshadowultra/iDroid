package dev.idroid.panel;

import android.content.Context;
import android.os.Build;
import android.system.Os;
import android.system.StructStat;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Offline Metal shader (.metallib) baker and Mach-O patch-offset sidecar (IDTP0001) pre-scanner.
 *
 * Triggered from three paths:
 *   1. Automatically after IPA unpack (enqueueBundle),
 *   2. Automatically on background idle 3 seconds after SpringBoard HomeReady (scheduleIdleWarm),
 *   3. Manually from Settings -> Fast-Launch & Caching (startManualBake).
 *
 * Safety invariants:
 *   - Runs on a single low-priority daemon worker thread (never contends with foreground UI/GPU).
 *   - Pauses cleanly whenever DisplayLink.thermalStatus() >= 2 (Android Moderate+).
 *   - Respects gpu/cache/warm-bad.txt quarantine and adds any archive whose offline compile helper
 *     crashes or times out (15 s cap) to warm-bad.txt.
 *   - Writes IDTP0001 Mach-O patch-offset sidecars byte-compatible with kernel/loader.cpp atomically.
 */
final class ShaderBaker {
    private static final String TAG = "iDroid";

    static final int MTLB_MAGIC = 0x424C544D; // 'M','T','L','B' little-endian
    static final int MACHO_64_MAGIC = 0xFEEDFACF;
    static final int CPU_TYPE_ARM64 = 0x0100000C;
    static final int LC_SEGMENT_64 = 0x19;
    static final int PROT_EXEC = 0x4;
    static final int THERMAL_PAUSE_THRESHOLD = 2; // Android THERMAL_STATUS_MODERATE

    private static final byte[] SIDECAR_MAGIC = {'I', 'D', 'T', 'P', '0', '0', '0', '1'};
    private static final int SIDECAR_VERSION = 1;
    private static final int SIDECAR_HEADER_BYTES = 80;
    private static final int MAX_SIDECAR_ENTRIES = 65536;
    private static final int MRS_TPIDR_MASK = 0xFFFFFFE0;
    private static final int MRS_TPIDRRO_EL0 = 0xD53BD060;
    private static final int MRS_TPIDR_EL0 = 0xD53BD040;
    private static final long FNV1A_OFFSET_BASIS = 0xcbf29ce484222325L;
    private static final long FNV1A_PRIME = 0x100000001b3L;
    private static final long COMPILE_TIMEOUT_SECS = 15L;
    private static final long IDLE_SETTLE_DELAY_MS = 3000L;

    enum State {
        IDLE,
        SCANNING,
        BAKING,
        PAUSED_THERMAL,
        READY
    }

    static final class Metrics {
        final int patchCacheEntries;
        final long patchCacheBytes;
        final int bakedShaderCount;
        final int warmedPsoCount;
        final State state;
        final boolean running;
        final int doneCount;
        final int totalCount;

        Metrics(int patchCacheEntries, long patchCacheBytes, int bakedShaderCount,
                int warmedPsoCount, State state, boolean running, int doneCount, int totalCount) {
            this.patchCacheEntries = patchCacheEntries;
            this.patchCacheBytes = patchCacheBytes;
            this.bakedShaderCount = bakedShaderCount;
            this.warmedPsoCount = warmedPsoCount;
            this.state = state;
            this.running = running;
            this.doneCount = doneCount;
            this.totalCount = totalCount;
        }

        String statusLabel() {
            switch (state) {
                case SCANNING:
                    return "Scanning bundles…";
                case BAKING:
                    return totalCount > 0
                            ? ("Baking " + doneCount + " / " + totalCount)
                            : "Baking caches…";
                case PAUSED_THERMAL:
                    return "Paused · Thermal";
                case READY:
                    return "Ready";
                case IDLE:
                default:
                    return "Idle";
            }
        }
    }

    interface Listener {
        void onStateChanged(Metrics metrics);
    }

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "idroid-shader-baker");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "idroid-baker-idle");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean CANCEL_REQUESTED = new AtomicBoolean(false);
    private static volatile State currentState = State.IDLE;
    private static volatile int currentDone = 0;
    private static volatile int currentTotal = 0;
    private static ScheduledFuture<?> pendingIdleTask;

    private ShaderBaker() { }

    static void addListener(Listener l) {
        if (l != null) LISTENERS.addIfAbsent(l);
    }

    static void removeListener(Listener l) {
        if (l != null) LISTENERS.remove(l);
    }

    static boolean isRunning() {
        return RUNNING.get();
    }

    static Metrics snapshot(Context c) {
        int patchCount = DeviceProfile.patchCacheCount(c);
        long patchBytes = DeviceProfile.patchCacheSizeBytes(c);
        int bakedCount = readBakedCount(c);
        int warmedPsos = readWarmedPsoCount(c);
        return new Metrics(patchCount, patchBytes, bakedCount, warmedPsos,
                currentState, RUNNING.get(), currentDone, currentTotal);
    }

    /** Enqueues non-blocking shader baking & Mach-O patch pre-scanning for a single app bundle. */
    static void enqueueBundle(Context c, File bundleRoot) {
        if (c == null || bundleRoot == null || !bundleRoot.exists()) return;
        DeviceProfile.Config cfg = DeviceProfile.load(c);
        if (!cfg.fastLaunchEnabled || !cfg.autoBakeShaders) return;
        final Context app = c.getApplicationContext();
        WORKER.execute(() -> runPass(app, bundleRoot, cfg.patchOffsetCache));
    }

    /** Schedules a background idle pass 3 seconds after HomeReady if thermal & settings permit. */
    static synchronized void scheduleIdleWarm(Context c) {
        if (c == null) return;
        DeviceProfile.Config cfg = DeviceProfile.load(c);
        if (!cfg.fastLaunchEnabled || !cfg.autoBakeShaders) return;
        if (pendingIdleTask != null) {
            pendingIdleTask.cancel(false);
            pendingIdleTask = null;
        }
        final Context app = c.getApplicationContext();
        pendingIdleTask = SCHEDULER.schedule(() -> {
            if (RUNNING.get()) return;
            DeviceProfile.Config latest = DeviceProfile.load(app);
            if (!latest.fastLaunchEnabled || !latest.autoBakeShaders) return;
            WORKER.execute(() -> runPass(app, null, latest.patchOffsetCache));
        }, IDLE_SETTLE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    /** Starts an explicit user-triggered bake of all installed iOS app bundles from Settings. */
    static boolean startManualBake(Context c) {
        if (c == null) return false;
        if (RUNNING.get()) return false;
        CANCEL_REQUESTED.set(false);
        final Context app = c.getApplicationContext();
        final DeviceProfile.Config cfg = DeviceProfile.load(app);
        WORKER.execute(() -> runPass(app, null, cfg.patchOffsetCache));
        return true;
    }

    /** Requests cooperative cancellation of any active bake pass. */
    static synchronized void cancel() {
        CANCEL_REQUESTED.set(true);
        if (pendingIdleTask != null) {
            pendingIdleTask.cancel(false);
            pendingIdleTask = null;
        }
    }

    /** Cancels active work and removes baked shader index & patch sidecar caches. */
    static long clearAll(Context c) {
        cancel();
        long freed = DeviceProfile.clearLaunchCaches(c);
        currentState = State.IDLE;
        currentDone = 0;
        currentTotal = 0;
        notifyListeners(c);
        return freed;
    }

    private static void runPass(Context app, File singleBundle, boolean scanMachoSidecars) {
        if (!RUNNING.compareAndSet(false, true)) return;
        CANCEL_REQUESTED.set(false);
        currentDone = 0;
        currentTotal = 0;
        currentState = State.SCANNING;
        notifyListeners(app);

        try {
            if (DisplayLink.thermalStatus() >= THERMAL_PAUSE_THRESHOLD) {
                currentState = State.PAUSED_THERMAL;
                notifyListeners(app);
                Log.i(TAG, "ShaderBaker: paused before start due to thermal status " + DisplayLink.thermalStatus());
                return;
            }

            List<File> metallibs = new ArrayList<>();
            List<File> machoBinaries = new ArrayList<>();
            List<File> roots = collectScanRoots(app, singleBundle);
            for (File root : roots) {
                if (CANCEL_REQUESTED.get()) break;
                collectAssets(root, metallibs, scanMachoSidecars ? machoBinaries : null, 0);
            }

            currentTotal = metallibs.size() + machoBinaries.size();
            currentState = State.BAKING;
            notifyListeners(app);

            File cacheDir = DeviceProfile.gpuCacheDir(app);
            cacheDir.mkdirs();
            File patchDir = DeviceProfile.patchCacheDir(app);
            if (scanMachoSidecars) patchDir.mkdirs();

            JSONObject bakedIndex = loadBakedIndex(app);
            Set<String> quarantine = loadQuarantine(app);
            File compileHelper = new File(app.getApplicationInfo().nativeLibraryDir, "libreims_vgpu_compile.so");
            boolean indexDirty = false;
            boolean pausedThermal = false;

            // Stage 1: Validate & bake Metal .metallib shader archives.
            for (File lib : metallibs) {
                if (CANCEL_REQUESTED.get()) break;
                if (DisplayLink.thermalStatus() >= THERMAL_PAUSE_THRESHOLD) {
                    pausedThermal = true;
                    break;
                }
                if (bakeMetallib(lib, cacheDir, compileHelper, bakedIndex, quarantine, app)) {
                    indexDirty = true;
                }
                currentDone++;
                notifyListeners(app);
            }
            if (indexDirty) {
                saveBakedIndexAtomic(app, bakedIndex);
            }

            // Stage 2: Pre-scan Mach-O arm64/arm64e executables/frameworks into IDTP0001 .tpc sidecars.
            if (!pausedThermal && !CANCEL_REQUESTED.get() && scanMachoSidecars) {
                for (File bin : machoBinaries) {
                    if (CANCEL_REQUESTED.get()) break;
                    if (DisplayLink.thermalStatus() >= THERMAL_PAUSE_THRESHOLD) {
                        pausedThermal = true;
                        break;
                    }
                    prescanMachoBinary(bin, patchDir);
                    currentDone++;
                    if (currentDone % 4 == 0 || currentDone == currentTotal) {
                        notifyListeners(app);
                    }
                }
            }

            if (pausedThermal) {
                currentState = State.PAUSED_THERMAL;
            } else if (CANCEL_REQUESTED.get()) {
                currentState = State.IDLE;
            } else {
                currentState = State.READY;
            }
        } catch (Throwable t) {
            Log.w(TAG, "ShaderBaker pass failed", t);
            currentState = State.IDLE;
        } finally {
            RUNNING.set(false);
            notifyListeners(app);
        }
    }

    private static List<File> collectScanRoots(Context app, File singleBundle) {
        List<File> roots = new ArrayList<>();
        if (singleBundle != null && singleBundle.exists()) {
            roots.add(singleBundle);
            return roots;
        }
        File home = Kernel.home(app);
        File[] candidates = new File[] {
                new File(home, "root/var/containers/Bundle/Application"),
                new File(home, "root/private/var/containers/Bundle/Application"),
                new File(home, "root/Applications")
        };
        Set<String> seenCanonical = new HashSet<>();
        for (File dir : candidates) {
            if (!dir.isDirectory()) continue;
            try {
                String canon = dir.getCanonicalPath();
                if (seenCanonical.add(canon)) roots.add(dir);
            } catch (IOException ignored) {
                roots.add(dir);
            }
        }
        return roots;
    }

    private static void collectAssets(File dir, List<File> metallibs, List<File> machos, int depth) {
        if (dir == null || !dir.exists() || depth > 6) return;
        if (metallibs.size() >= 256 && (machos == null || machos.size() >= 256)) return;
        if (dir.isFile()) {
            classifyFile(dir, metallibs, machos);
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File ch : children) {
            if (CANCEL_REQUESTED.get()) return;
            String name = ch.getName();
            if (name.equals(".") || name.equals("..") || name.equals("_CodeSignature")) continue;
            if (ch.isDirectory()) {
                if (name.endsWith(".lproj") || name.equals("SC_Info")) continue;
                collectAssets(ch, metallibs, machos, depth + 1);
            } else if (ch.isFile()) {
                classifyFile(ch, metallibs, machos);
            }
        }
    }

    private static void classifyFile(File f, List<File> metallibs, List<File> machos) {
        long len = f.length();
        if (len < 32 || len > (128L << 20)) return;
        String name = f.getName();
        if (name.endsWith(".metallib")) {
            if (metallibs.size() < 256) metallibs.add(f);
            return;
        }
        if (machos == null || machos.size() >= 256) return;
        // Mach-O executables inside .app / .framework or .dylib files (no extension or .dylib/.framework binary).
        if (name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".plist")
                || name.endsWith(".nib") || name.endsWith(".car") || name.endsWith(".json")
                || name.endsWith(".strings") || name.endsWith(".ttf") || name.endsWith(".otf")
                || name.endsWith(".mp3") || name.endsWith(".wav") || name.endsWith(".zip")) {
            return;
        }
        if (hasMacho64Arm64Header(f)) {
            machos.add(f);
        }
    }

    private static boolean hasMacho64Arm64Header(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] hdr = new byte[8];
            if (in.read(hdr) != 8) return false;
            ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            int magic = bb.getInt(0);
            int cputype = bb.getInt(4);
            return magic == MACHO_64_MAGIC && cputype == CPU_TYPE_ARM64;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean bakeMetallib(File lib, File cacheDir, File compileHelper,
                                        JSONObject bakedIndex, Set<String> quarantine, Context app) {
        byte[] header = new byte[128];
        int hdrRead;
        try (FileInputStream in = new FileInputStream(lib)) {
            hdrRead = in.read(header);
        } catch (IOException e) {
            return false;
        }
        if (hdrRead < 16) return false;
        int magic = ByteBuffer.wrap(header, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
        if (magic != MTLB_MAGIC) return false;

        String sha256 = sha256File(lib);
        if (sha256 == null || sha256.isEmpty()) return false;
        if (quarantine.contains(sha256)) return false;

        JSONObject existing = bakedIndex.optJSONObject(sha256);
        if (existing != null && existing.optLong("size", -1L) == lib.length()) {
            return false; // Already baked & unchanged
        }

        boolean compiledWithHelper = false;
        if (compileHelper != null && compileHelper.isFile() && compileHelper.canExecute()) {
            compiledWithHelper = invokeCompileHelper(compileHelper, lib, cacheDir, sha256, quarantine, app);
            if (!compiledWithHelper && quarantine.contains(sha256)) {
                return false;
            }
        }

        try {
            JSONObject entry = new JSONObject();
            entry.put("name", lib.getName());
            entry.put("size", lib.length());
            entry.put("mtime", lib.lastModified());
            entry.put("compiled", compiledWithHelper);
            bakedIndex.put(sha256, entry);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean invokeCompileHelper(File helper, File metallib, File cacheDir,
                                               String hash, Set<String> quarantine, Context app) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(helper.getPath(), "--bake-metallib", metallib.getPath());
            pb.environment().put("IDROID_CACHE_DIR", cacheDir.getPath());
            pb.environment().put("IDROID_SHADER_CACHE_DIR", cacheDir.getPath());
            pb.redirectErrorStream(true);
            p = pb.start();
            boolean finished = p.waitFor(COMPILE_TIMEOUT_SECS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                appendQuarantine(app, hash, quarantine);
                Log.w(TAG, "ShaderBaker: compile helper timed out on " + metallib.getName() + ", quarantined");
                return false;
            }
            int code = p.exitValue();
            if (code == 0) return true;
            // Exit codes > 128 indicate signal crash (SIGSEGV/SIGABRT) -> quarantine immediately.
            if (code > 128) {
                appendQuarantine(app, hash, quarantine);
                Log.w(TAG, "ShaderBaker: compile helper crashed (rc=" + code + ") on "
                        + metallib.getName() + ", quarantined");
            }
            return false;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (p != null) p.destroyForcibly();
            return false;
        }
    }

    /**
     * Scans a Mach-O 64-bit arm64/arm64e binary's executable LC_SEGMENT_64 sections for
     * `mrs xN, tpidrro_el0` / `mrs xN, tpidr_el0` instructions and writes atomic IDTP0001
     * `.tpc` sidecars matching `kernel/loader.cpp` byte-for-byte.
     */
    private static void prescanMachoBinary(File bin, File patchDir) {
        StructStat st;
        try {
            st = Os.stat(bin.getPath());
        } catch (Throwable ignored) {
            return;
        }
        long dev = st.st_dev;
        long ino = st.st_ino;
        long fileSize = st.st_size;
        long mtimeSec = Build.VERSION.SDK_INT >= 27 ? st.st_mtim.tv_sec : st.st_mtime;
        long mtimeNsec = Build.VERSION.SDK_INT >= 27 ? st.st_mtim.tv_nsec : 0L;

        try (RandomAccessFile raf = new RandomAccessFile(bin, "r")) {
            if (raf.length() < 32) return;
            byte[] hdr = new byte[32];
            raf.readFully(hdr);
            ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            int magic = hb.getInt(0);
            int cputype = hb.getInt(4);
            int ncmds = hb.getInt(16);
            int sizeofcmds = hb.getInt(20);
            if (magic != MACHO_64_MAGIC || cputype != CPU_TYPE_ARM64) return;
            if (ncmds <= 0 || ncmds > 4096 || sizeofcmds <= 0 || sizeofcmds > (4 << 20)) return;
            if (32L + sizeofcmds > raf.length()) return;

            byte[] cmds = new byte[sizeofcmds];
            raf.readFully(cmds);
            ByteBuffer cb = ByteBuffer.wrap(cmds).order(ByteOrder.LITTLE_ENDIAN);

            int off = 0;
            for (int i = 0; i < ncmds && off + 8 <= sizeofcmds; i++) {
                int cmd = cb.getInt(off);
                int cmdsize = cb.getInt(off + 4);
                if (cmdsize < 8 || off + cmdsize > sizeofcmds) break;
                if (cmd == LC_SEGMENT_64 && cmdsize >= 72) {
                    long segFileOff = cb.getLong(off + 40);
                    long segFileSize = cb.getLong(off + 48);
                    int initProt = cb.getInt(off + 60);
                    if ((initProt & PROT_EXEC) != 0 && segFileSize >= 4
                            && segFileOff >= 0 && segFileOff + segFileSize <= raf.length()
                            && segFileSize <= (64L << 20)) {
                        File sidecar = sidecarFileFor(patchDir, ino, fileSize, segFileOff, segFileSize);
                        if (!isSidecarFresh(sidecar, dev, ino, fileSize, mtimeSec, mtimeNsec, segFileOff, segFileSize)) {
                            int[] offsets = scanSegmentOffsets(raf, segFileOff, segFileSize);
                            if (offsets != null && offsets.length <= MAX_SIDECAR_ENTRIES) {
                                writeSidecarAtomic(sidecar, dev, ino, fileSize, mtimeSec, mtimeNsec,
                                        segFileOff, segFileSize, offsets);
                            }
                        }
                    }
                }
                off += cmdsize;
            }
        } catch (IOException ignored) {
        }
    }

    private static int[] scanSegmentOffsets(RandomAccessFile raf, long fileOff, long fileSize) throws IOException {
        raf.seek(fileOff);
        byte[] chunk = new byte[65536];
        int[] out = new int[128];
        int count = 0;
        long pos = 0;
        while (pos < fileSize) {
            if (CANCEL_REQUESTED.get()) return null;
            int toRead = (int) Math.min(chunk.length, fileSize - pos);
            toRead &= ~3;
            if (toRead <= 0) break;
            raf.readFully(chunk, 0, toRead);
            for (int i = 0; i < toRead; i += 4) {
                int insn = (chunk[i] & 0xFF)
                        | ((chunk[i + 1] & 0xFF) << 8)
                        | ((chunk[i + 2] & 0xFF) << 16)
                        | ((chunk[i + 3] & 0xFF) << 24);
                int masked = insn & MRS_TPIDR_MASK;
                if (masked == MRS_TPIDRRO_EL0 || masked == MRS_TPIDR_EL0) {
                    if (count >= MAX_SIDECAR_ENTRIES) return null;
                    if (count == out.length) {
                        int[] grown = new int[Math.min(MAX_SIDECAR_ENTRIES, out.length * 2)];
                        System.arraycopy(out, 0, grown, 0, count);
                        out = grown;
                    }
                    out[count++] = (int) (pos + i);
                }
            }
            pos += toRead;
        }
        int[] exact = new int[count];
        System.arraycopy(out, 0, exact, 0, count);
        return exact;
    }

    static File sidecarFileFor(File patchDir, long ino, long fileSize, long fileOff, long regionLen) {
        ByteBuffer key = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        key.putLong(ino);
        key.putLong(fileSize);
        key.putLong(fileOff);
        key.putLong(regionLen);
        long hash = fnv1a64(key.array(), 0, 32, FNV1A_OFFSET_BASIS);
        return new File(patchDir, String.format(Locale.US, "%016x.tpc", hash));
    }

    private static boolean isSidecarFresh(File sidecar, long dev, long ino, long fileSize,
                                          long mtimeSec, long mtimeNsec, long fileOff, long regionLen) {
        if (!sidecar.isFile() || sidecar.length() < SIDECAR_HEADER_BYTES) return false;
        byte[] hdr = new byte[SIDECAR_HEADER_BYTES];
        try (FileInputStream in = new FileInputStream(sidecar)) {
            if (in.read(hdr) != SIDECAR_HEADER_BYTES) return false;
        } catch (IOException ignored) {
            return false;
        }
        for (int i = 0; i < SIDECAR_MAGIC.length; i++) {
            if (hdr[i] != SIDECAR_MAGIC[i]) return false;
        }
        ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getInt(8) != SIDECAR_VERSION) return false;
        return bb.getLong(16) == dev
                && bb.getLong(24) == ino
                && bb.getLong(32) == fileSize
                && bb.getLong(40) == mtimeSec
                && bb.getLong(48) == mtimeNsec
                && bb.getLong(56) == fileOff
                && bb.getLong(64) == regionLen;
    }

    private static void writeSidecarAtomic(File sidecar, long dev, long ino, long fileSize,
                                           long mtimeSec, long mtimeNsec, long fileOff, long regionLen,
                                           int[] offsets) throws IOException {
        ByteBuffer hdr = ByteBuffer.allocate(SIDECAR_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put(SIDECAR_MAGIC);
        hdr.putInt(SIDECAR_VERSION);
        hdr.putInt(offsets.length);
        hdr.putLong(dev);
        hdr.putLong(ino);
        hdr.putLong(fileSize);
        hdr.putLong(mtimeSec);
        hdr.putLong(mtimeNsec);
        hdr.putLong(fileOff);
        hdr.putLong(regionLen);
        hdr.putLong(0L); // checksum placeholder for hashing

        ByteBuffer body = ByteBuffer.allocate(offsets.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int off : offsets) body.putInt(off);

        long h = fnv1a64(hdr.array(), 0, SIDECAR_HEADER_BYTES, FNV1A_OFFSET_BASIS);
        if (offsets.length > 0) {
            h = fnv1a64(body.array(), 0, body.capacity(), h);
        }
        hdr.putLong(72, h);

        File tmp = new File(sidecar.getPath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(hdr.array());
            if (offsets.length > 0) fos.write(body.array());
            fos.getFD().sync();
        }
        if (!tmp.renameTo(sidecar)) {
            tmp.delete();
        }
    }

    static long fnv1a64(byte[] data, int off, int len, long seed) {
        long h = seed;
        for (int i = off; i < off + len; i++) {
            h ^= (data[i] & 0xFFL);
            h *= FNV1A_PRIME;
        }
        return h;
    }

    private static String sha256File(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) {
                md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            return sb.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static File bakedIndexFile(Context c) {
        return new File(DeviceProfile.gpuCacheDir(c), "baked-index.json");
    }

    private static JSONObject loadBakedIndex(Context c) {
        File f = bakedIndexFile(c);
        if (!f.isFile() || f.length() == 0 || f.length() > (2L << 20)) return new JSONObject();
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] raw = new byte[(int) f.length()];
            int off = 0;
            while (off < raw.length) {
                int n = in.read(raw, off, raw.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new JSONObject(new String(raw, 0, off, StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            return new JSONObject();
        }
    }

    private static void saveBakedIndexAtomic(Context c, JSONObject obj) {
        File dst = bakedIndexFile(c);
        File parent = dst.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(dst.getPath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        } catch (IOException ignored) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(dst)) tmp.delete();
    }

    private static int readBakedCount(Context c) {
        return loadBakedIndex(c).length();
    }

    private static int readWarmedPsoCount(Context c) {
        File f = new File(DeviceProfile.gpuCacheDir(c), "prewarm-status.json");
        if (!f.isFile() || f.length() == 0 || f.length() > 8192) return 0;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] raw = new byte[(int) f.length()];
            int n = in.read(raw);
            if (n <= 0) return 0;
            JSONObject obj = new JSONObject(new String(raw, 0, n, StandardCharsets.UTF_8));
            return Math.max(0, obj.optInt("warmed", 0));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static Set<String> loadQuarantine(Context c) {
        Set<String> out = new HashSet<>();
        File q = DeviceProfile.quarantineFile(c);
        if (!q.isFile()) return out;
        try (BufferedReader r = new BufferedReader(new FileReader(q))) {
            for (String line; (line = r.readLine()) != null; ) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) out.add(trimmed);
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    private static void appendQuarantine(Context c, String hash, Set<String> quarantine) {
        if (hash == null || hash.isEmpty() || !quarantine.add(hash)) return;
        File q = DeviceProfile.quarantineFile(c);
        File parent = q.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileWriter fw = new FileWriter(q, true)) {
            fw.write(hash);
            fw.write('\n');
        } catch (IOException ignored) {
        }
    }

    private static void notifyListeners(Context c) {
        if (LISTENERS.isEmpty()) return;
        Metrics m = snapshot(c);
        for (Listener l : LISTENERS) {
            try {
                l.onStateChanged(m);
            } catch (Throwable ignored) {
            }
        }
    }
}
