package dev.idroid.panel;

import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Custom Vulkan driver manager (Adrenotools ZIP packages for Mesa Turnip & experimental PanVK).
 *
 * Imports driver archives through Android's zero-permission Storage Access Framework (SAF),
 * enforces Zip-Slip canonical path validation, verifies ELF64 AArch64 ET_DYN binary headers,
 * pins SHA-256 digests in files/gpu/drivers/registry.json, and guards every boot with a
 * one-boot crash rollback canary (ARMED -> VERIFIED | ROLLED_BACK).
 */
final class DriverManager {
    private static final String TAG = "iDroid";
    static final String STOCK_ID = "stock";

    static final String STATUS_READY = "ready";
    static final String STATUS_VERIFIED = "verified";
    static final String STATUS_ROLLED_BACK = "rolled_back";

    private static final String CANARY_IDLE = "IDLE";
    private static final String CANARY_ARMED = "ARMED";
    private static final String CANARY_VERIFIED = "VERIFIED";
    private static final String CANARY_ROLLED_BACK = "ROLLED_BACK";

    private static final int MAX_ZIP_ENTRIES = 128;
    private static final long MAX_UNCOMPRESSED_BYTES = 128L * 1024L * 1024L;

    static final class DriverRecord {
        final String id;
        final String name;
        final String vendor;
        final String driverVersion;
        final String libraryName;
        final String targetFamily; // turnip | panvk | generic
        final int minApi;
        final String sha256;
        final String dirPath;
        final String soPath;
        String status; // ready | verified | rolled_back
        long importedAtMs;
        String rollbackReason;

        DriverRecord(String id, String name, String vendor, String driverVersion,
                     String libraryName, String targetFamily, int minApi,
                     String sha256, String dirPath, String soPath,
                     String status, long importedAtMs, String rollbackReason) {
            this.id = id;
            this.name = name;
            this.vendor = vendor;
            this.driverVersion = driverVersion;
            this.libraryName = libraryName;
            this.targetFamily = targetFamily;
            this.minApi = minApi;
            this.sha256 = sha256;
            this.dirPath = dirPath;
            this.soPath = soPath;
            this.status = status;
            this.importedAtMs = importedAtMs;
            this.rollbackReason = rollbackReason;
        }

        String displayLabel() {
            if (driverVersion != null && !driverVersion.isEmpty()) {
                return name + " (" + driverVersion + ")";
            }
            return name;
        }

        JSONObject toJson() throws Exception {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("vendor", vendor);
            o.put("driverVersion", driverVersion);
            o.put("libraryName", libraryName);
            o.put("targetFamily", targetFamily);
            o.put("minApi", minApi);
            o.put("sha256", sha256);
            o.put("dirPath", dirPath);
            o.put("soPath", soPath);
            o.put("status", status);
            o.put("importedAtMs", importedAtMs);
            o.put("rollbackReason", rollbackReason != null ? rollbackReason : "");
            return o;
        }

        static DriverRecord fromJson(JSONObject o) {
            return new DriverRecord(
                    o.optString("id", ""),
                    o.optString("name", "Custom Driver"),
                    o.optString("vendor", "Unknown"),
                    o.optString("driverVersion", ""),
                    o.optString("libraryName", ""),
                    o.optString("targetFamily", "generic"),
                    o.optInt("minApi", 28),
                    o.optString("sha256", ""),
                    o.optString("dirPath", ""),
                    o.optString("soPath", ""),
                    o.optString("status", STATUS_READY),
                    o.optLong("importedAtMs", 0L),
                    o.optString("rollbackReason", "")
            );
        }
    }

    static final class RollbackEvent {
        final boolean rolledBack;
        final String driverId;
        final String driverName;
        final String reason;

        RollbackEvent(boolean rolledBack, String driverId, String driverName, String reason) {
            this.rolledBack = rolledBack;
            this.driverId = driverId;
            this.driverName = driverName;
            this.reason = reason;
        }
    }

    private DriverManager() { }

    static File driversRoot(Context c) {
        return new File(Kernel.home(c), "gpu/drivers");
    }

    static File registryFile(Context c) {
        return new File(driversRoot(c), "registry.json");
    }

    static File canaryFile(Context c) {
        return new File(driversRoot(c), "boot-canary.json");
    }

    static List<DriverRecord> listDrivers(Context c) {
        List<DriverRecord> out = new ArrayList<>();
        File reg = registryFile(c);
        if (!reg.exists()) return out;
        try {
            JSONObject root = new JSONObject(readUtf8(reg));
            JSONArray arr = root.optJSONArray("drivers");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                DriverRecord rec = DriverRecord.fromJson(o);
                if (!rec.id.isEmpty() && new File(rec.soPath).isFile()) {
                    out.add(rec);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "DriverManager: failed to read registry", e);
        }
        return out;
    }

    static DriverRecord findDriver(Context c, String id) {
        if (id == null || id.isEmpty() || STOCK_ID.equals(id)) return null;
        for (DriverRecord r : listDrivers(c)) {
            if (id.equals(r.id)) return r;
        }
        return null;
    }

    static DriverRecord getActiveDriver(Context c) {
        DeviceProfile.Config cfg = DeviceProfile.load(c);
        return findDriver(c, cfg.activeDriverId);
    }

    static boolean deleteDriver(Context c, String id) {
        if (id == null || id.isEmpty() || STOCK_ID.equals(id)) return false;
        List<DriverRecord> all = listDrivers(c);
        List<DriverRecord> kept = new ArrayList<>();
        DriverRecord removed = null;
        for (DriverRecord r : all) {
            if (id.equals(r.id)) removed = r;
            else kept.add(r);
        }
        if (removed == null) return false;
        deleteRecursive(new File(removed.dirPath));
        saveRegistry(c, kept);
        DeviceProfile.Config cfg = DeviceProfile.load(c);
        if (id.equals(cfg.activeDriverId)) {
            cfg.activeDriverId = STOCK_ID;
            DeviceProfile.save(c, cfg);
        }
        return true;
    }

    /**
     * Imports an Adrenotools-formatted Vulkan driver .zip archive from a SAF document URI.
     * Validates meta.json, minApi, Zip-Slip paths, and ELF64 AArch64 ET_DYN binary header.
     */
    static DriverRecord importDriverZip(Context c, Uri uri) throws IOException {
        if (uri == null) throw new IOException("No driver archive selected");
        File root = driversRoot(c);
        root.mkdirs();
        File stage = new File(root, ".stage-" + System.currentTimeMillis());
        if (!stage.mkdirs()) throw new IOException("Unable to create driver staging directory");

        try {
            String stageCanonical = stage.getCanonicalPath();
            int entries = 0;
            long totalBytes = 0;
            try (InputStream raw = c.getContentResolver().openInputStream(uri)) {
                if (raw == null) throw new IOException("Unable to open selected driver archive");
                try (ZipInputStream zis = new ZipInputStream(raw)) {
                    byte[] buf = new byte[32768];
                    for (ZipEntry ze; (ze = zis.getNextEntry()) != null; ) {
                        entries++;
                        if (entries > MAX_ZIP_ENTRIES) {
                            throw new IOException("Driver archive has too many entries");
                        }
                        String name = ze.getName();
                        if (name == null || name.isEmpty() || name.startsWith("/") || name.contains("..")) {
                            throw new IOException("Unsafe path in driver archive: " + name);
                        }
                        File dest = new File(stage, name);
                        String destCanonical = dest.getCanonicalPath();
                        if (!destCanonical.equals(stageCanonical)
                                && !destCanonical.startsWith(stageCanonical + File.separator)) {
                            throw new IOException("Zip-Slip path rejected: " + name);
                        }
                        if (ze.isDirectory()) {
                            dest.mkdirs();
                        } else {
                            File parent = dest.getParentFile();
                            if (parent != null) parent.mkdirs();
                            try (FileOutputStream fos = new FileOutputStream(dest)) {
                                for (int n; (n = zis.read(buf)) > 0; ) {
                                    totalBytes += n;
                                    if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                                        throw new IOException("Driver archive exceeds 128 MiB limit");
                                    }
                                    fos.write(buf, 0, n);
                                }
                            }
                        }
                        zis.closeEntry();
                    }
                }
            }

            File metaFile = findFileIgnoreCase(stage, "meta.json");
            if (metaFile == null || !metaFile.isFile()) {
                throw new IOException("Driver archive is missing Adrenotools meta.json");
            }
            JSONObject meta;
            try {
                meta = new JSONObject(readUtf8(metaFile));
            } catch (Exception e) {
                throw new IOException("Invalid meta.json in driver archive", e);
            }

            String driverName = meta.optString("name", "").trim();
            String vendor = meta.optString("vendor", "Mesa").trim();
            String driverVersion = meta.optString("driverVersion", "").trim();
            String libraryName = meta.optString("libraryName", "").trim();
            int minApi = meta.optInt("minApi", 28);

            if (driverName.isEmpty()) driverName = "Custom Vulkan Driver";
            if (libraryName.isEmpty() || libraryName.contains("/") || libraryName.contains("\\")
                    || libraryName.contains("..") || !libraryName.endsWith(".so")) {
                throw new IOException("Invalid libraryName in meta.json: " + libraryName);
            }
            if (minApi > Build.VERSION.SDK_INT) {
                throw new IOException("Driver requires Android API " + minApi
                        + " (device is API " + Build.VERSION.SDK_INT + ")");
            }

            File stagedSo = new File(metaFile.getParentFile(), libraryName);
            if (!stagedSo.isFile()) {
                stagedSo = findFileIgnoreCase(stage, libraryName);
            }
            if (stagedSo == null || !stagedSo.isFile()) {
                throw new IOException("Driver library not found in archive: " + libraryName);
            }

            String elfErr = verifyElf64Aarch64(stagedSo);
            if (elfErr != null) {
                throw new IOException("Driver binary validation failed: " + elfErr);
            }

            String sha256 = sha256File(stagedSo);
            String id = sha256.substring(0, 12);
            String targetFamily = classifyFamily(driverName, vendor, libraryName);

            File targetDir = new File(root, id);
            if (targetDir.exists()) deleteRecursive(targetDir);
            File sourceDir = metaFile.getParentFile();
            if (!sourceDir.renameTo(targetDir)) {
                copyRecursive(sourceDir, targetDir);
            }
            if (stage.exists()) deleteRecursive(stage);

            File finalSo = new File(targetDir, libraryName);
            if (!finalSo.isFile()) {
                throw new IOException("Failed to stage driver library " + libraryName);
            }

            DriverRecord rec = new DriverRecord(
                    id,
                    driverName,
                    vendor,
                    driverVersion,
                    libraryName,
                    targetFamily,
                    minApi,
                    sha256,
                    targetDir.getPath(),
                    finalSo.getPath(),
                    STATUS_READY,
                    System.currentTimeMillis(),
                    ""
            );

            List<DriverRecord> all = listDrivers(c);
            List<DriverRecord> updated = new ArrayList<>();
            for (DriverRecord existing : all) {
                if (!existing.id.equals(rec.id)) updated.add(existing);
            }
            updated.add(rec);
            saveRegistry(c, updated);
            return rec;
        } catch (IOException e) {
            deleteRecursive(stage);
            throw e;
        }
    }

    /** Arms the one-boot crash rollback canary before starting gpu-host with a custom ICD. */
    static void armCanary(Context c, DriverRecord drv) {
        if (drv == null) return;
        try {
            driversRoot(c).mkdirs();
            JSONObject o = new JSONObject();
            o.put("state", CANARY_ARMED);
            o.put("driverId", drv.id);
            o.put("driverName", drv.displayLabel());
            o.put("armedAtMs", System.currentTimeMillis());
            o.put("reason", "");
            writeAtomic(canaryFile(c), o.toString(2));
        } catch (Exception e) {
            Log.w(TAG, "DriverManager: failed to arm canary", e);
        }
    }

    /** Marks the active custom driver boot healthy once gpu-host is listening on its socket. */
    static void confirmBootHealthy(Context c) {
        File cf = canaryFile(c);
        if (!cf.exists()) return;
        try {
            JSONObject o = new JSONObject(readUtf8(cf));
            if (!CANARY_ARMED.equals(o.optString("state", ""))) return;
            String driverId = o.optString("driverId", "");
            o.put("state", CANARY_VERIFIED);
            o.put("verifiedAtMs", System.currentTimeMillis());
            writeAtomic(cf, o.toString(2));
            updateDriverStatus(c, driverId, STATUS_VERIFIED, "");
        } catch (Exception e) {
            Log.w(TAG, "DriverManager: failed to confirm boot healthy", e);
        }
    }

    /** Immediately rolls back the active custom driver when gpu-host fails before listening. */
    static RollbackEvent recordBootFailure(Context c, String reason) {
        File cf = canaryFile(c);
        if (!cf.exists()) return new RollbackEvent(false, "", "", "");
        try {
            JSONObject o = new JSONObject(readUtf8(cf));
            String driverId = o.optString("driverId", "");
            String driverName = o.optString("driverName", "Custom Driver");
            String msg = (reason == null || reason.isEmpty())
                    ? "gpu-host exited before Vulkan initialization completed"
                    : reason;
            o.put("state", CANARY_ROLLED_BACK);
            o.put("rolledBackAtMs", System.currentTimeMillis());
            o.put("reason", msg);
            writeAtomic(cf, o.toString(2));
            updateDriverStatus(c, driverId, STATUS_ROLLED_BACK, msg);
            revertActiveToStock(c);
            Log.w(TAG, "DriverManager: rolled back custom driver " + driverName + " -> stock (" + msg + ")");
            return new RollbackEvent(true, driverId, driverName, msg);
        } catch (Exception e) {
            Log.w(TAG, "DriverManager: failed to record boot failure", e);
            return new RollbackEvent(false, "", "", "");
        }
    }

    /**
     * Checks whether the previous boot crashed while ARMED with a custom driver.
     * If so, transitions the canary to ROLLED_BACK and restores System Stock Vulkan.
     */
    static RollbackEvent checkAndRollbackIfCrashed(Context c) {
        File cf = canaryFile(c);
        if (!cf.exists()) return new RollbackEvent(false, "", "", "");
        try {
            JSONObject o = new JSONObject(readUtf8(cf));
            if (CANARY_ARMED.equals(o.optString("state", ""))) {
                return recordBootFailure(c, "Previous boot crashed during custom Vulkan driver startup");
            }
        } catch (Exception e) {
            Log.w(TAG, "DriverManager: canary inspection failed", e);
        }
        return new RollbackEvent(false, "", "", "");
    }

    static RollbackEvent lastRollbackEvent(Context c) {
        File cf = canaryFile(c);
        if (!cf.exists()) return new RollbackEvent(false, "", "", "");
        try {
            JSONObject o = new JSONObject(readUtf8(cf));
            if (CANARY_ROLLED_BACK.equals(o.optString("state", ""))) {
                return new RollbackEvent(
                        true,
                        o.optString("driverId", ""),
                        o.optString("driverName", "Custom Driver"),
                        o.optString("reason", "")
                );
            }
        } catch (Exception ignored) { }
        return new RollbackEvent(false, "", "", "");
    }

    static void clearRollbackNotice(Context c) {
        File cf = canaryFile(c);
        if (!cf.exists()) return;
        try {
            JSONObject o = new JSONObject();
            o.put("state", CANARY_IDLE);
            writeAtomic(cf, o.toString(2));
        } catch (Exception ignored) { }
    }

    /**
     * Verifies ELF64 little-endian AArch64 shared object header:
     *   magic = 0x7F 'E' 'L' 'F'
     *   EI_CLASS = 2 (64-bit)
     *   EI_DATA  = 1 (little-endian)
     *   e_type   = 3 (ET_DYN)
     *   e_machine = 183 (EM_AARCH64 / 0xB7)
     */
    static String verifyElf64Aarch64(File soFile) {
        if (soFile == null || !soFile.isFile() || soFile.length() < 64) {
            return "file missing or too small";
        }
        byte[] hdr = new byte[24];
        try (RandomAccessFile raf = new RandomAccessFile(soFile, "r")) {
            raf.readFully(hdr, 0, 20);
        } catch (IOException e) {
            return "unable to read ELF header";
        }
        if (hdr[0] != 0x7F || hdr[1] != 'E' || hdr[2] != 'L' || hdr[3] != 'F') {
            return "not an ELF binary";
        }
        if (hdr[4] != 2) return "not 64-bit ELF (ELF64 required)";
        if (hdr[5] != 1) return "not little-endian ELF";
        int eType = (hdr[16] & 0xFF) | ((hdr[17] & 0xFF) << 8);
        int eMachine = (hdr[18] & 0xFF) | ((hdr[19] & 0xFF) << 8);
        if (eType != 3) return "not a shared library (ET_DYN required)";
        if (eMachine != 183) return "not ARM64 / AArch64 (EM_AARCH64 required)";
        return null;
    }

    private static String classifyFamily(String name, String vendor, String lib) {
        String joined = (name + " " + vendor + " " + lib).toLowerCase(Locale.ROOT);
        if (joined.contains("turnip") || joined.contains("freedreno") || joined.contains("adreno")) {
            return "turnip";
        }
        if (joined.contains("panvk") || joined.contains("panfrost") || joined.contains("mali")) {
            return "panvk";
        }
        return "generic";
    }

    private static void revertActiveToStock(Context c) {
        DeviceProfile.Config cfg = DeviceProfile.load(c);
        if (!STOCK_ID.equals(cfg.activeDriverId)) {
            cfg.activeDriverId = STOCK_ID;
            DeviceProfile.save(c, cfg);
        }
    }

    private static void updateDriverStatus(Context c, String id, String status, String reason) {
        if (id == null || id.isEmpty()) return;
        List<DriverRecord> all = listDrivers(c);
        boolean changed = false;
        for (DriverRecord r : all) {
            if (id.equals(r.id)) {
                r.status = status;
                r.rollbackReason = reason != null ? reason : "";
                changed = true;
            }
        }
        if (changed) saveRegistry(c, all);
    }

    private static void saveRegistry(Context c, List<DriverRecord> records) {
        try {
            driversRoot(c).mkdirs();
            JSONObject root = new JSONObject();
            root.put("schema", 1);
            JSONArray arr = new JSONArray();
            for (DriverRecord r : records) arr.put(r.toJson());
            root.put("drivers", arr);
            writeAtomic(registryFile(c), root.toString(2));
        } catch (Exception e) {
            Log.w(TAG, "DriverManager: failed to save registry", e);
        }
    }

    private static File findFileIgnoreCase(File dir, String targetName) {
        File[] children = dir.listFiles();
        if (children == null) return null;
        for (File ch : children) {
            if (ch.isFile() && ch.getName().equalsIgnoreCase(targetName)) return ch;
        }
        for (File ch : children) {
            if (ch.isDirectory()) {
                File nested = findFileIgnoreCase(ch, targetName);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private static String sha256File(File f) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[32768];
            try (InputStream in = new FileInputStream(f)) {
                for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            return sb.toString();
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static String readUtf8(File f) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try (InputStream in = new FileInputStream(f)) {
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeAtomic(File target, String content) throws IOException {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new IOException("Unable to persist " + target.getName());
        }
    }

    private static void copyRecursive(File src, File dst) throws IOException {
        if (src.isDirectory()) {
            dst.mkdirs();
            File[] children = src.listFiles();
            if (children != null) {
                for (File ch : children) copyRecursive(ch, new File(dst, ch.getName()));
            }
        } else {
            File parent = dst.getParentFile();
            if (parent != null) parent.mkdirs();
            byte[] buf = new byte[32768];
            try (InputStream in = new FileInputStream(src);
                 FileOutputStream out = new FileOutputStream(dst)) {
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File ch : children) deleteRecursive(ch);
            }
        }
        f.delete();
    }
}
