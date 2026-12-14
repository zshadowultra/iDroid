package dev.idroid.panel;

import android.content.Context;
import android.content.res.AssetManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Manages the bundled clean-room Core Surgical SPIR-V Shader Pack and user-imported
 * .zip / .spv override packs via zero-permission Android SAF.
 *
 * Every .spv file is verified for exact SPIR-V binary framing (little-endian magic
 * 0x07230203, word-aligned length >= 20, non-zero ID bound, schema == 0, and exact
 * instruction word walk) before staging into files/gpu/shaders/.
 */
final class ShaderPackManager {
    private static final String TAG = "iDroid";
    private static final String ASSET_ROOT = "gpu/shaders";
    private static final int SPIRV_MAGIC = 0x07230203;
    private static final int MAX_ZIP_ENTRIES = 512;
    private static final long MAX_PACK_BYTES = 32L * 1024L * 1024L;

    static final class PackSummary {
        final String packVersion;
        final int bundledCount;
        final int totalActiveCount;
        final int importedCount;

        PackSummary(String packVersion, int bundledCount, int totalActiveCount, int importedCount) {
            this.packVersion = packVersion;
            this.bundledCount = bundledCount;
            this.totalActiveCount = totalActiveCount;
            this.importedCount = importedCount;
        }
    }

    static final class ImportResult {
        final int installedCount;
        final int rejectedCount;
        final String detail;

        ImportResult(int installedCount, int rejectedCount, String detail) {
            this.installedCount = installedCount;
            this.rejectedCount = rejectedCount;
            this.detail = detail;
        }
    }

    private ShaderPackManager() { }

    static File shadersRoot(Context c) {
        return DeviceProfile.shadersOverrideDir(c);
    }

    private static File stampFile(Context c) {
        return new File(shadersRoot(c), ".core-pack-state.json");
    }

    /**
     * Ensures the bundled Core Surgical SPIR-V Shader Pack from APK assets is extracted into
     * files/gpu/shaders/ (tier1/, tier2/, common/) without clobbering newer user imports.
     */
    static int ensureCorePackInstalled(Context c) {
        File destRoot = shadersRoot(c);
        destRoot.mkdirs();
        try {
            String assetManifestRaw = readAssetUtf8(c.getAssets(), ASSET_ROOT + "/manifest.json");
            if (assetManifestRaw == null || assetManifestRaw.isEmpty()) return 0;
            JSONObject manifest = new JSONObject(assetManifestRaw);
            String version = manifest.optString("packVersion", "1.0.0");
            JSONArray shaders = manifest.optJSONArray("shaders");
            if (shaders == null) return 0;

            boolean alreadyInstalled = false;
            File stamp = stampFile(c);
            if (stamp.isFile()) {
                try {
                    JSONObject cur = new JSONObject(readUtf8(stamp));
                    if (version.equals(cur.optString("packVersion", ""))
                            && countSpvFiles(destRoot) >= shaders.length()) {
                        alreadyInstalled = true;
                    }
                } catch (Exception ignored) { }
            }
            if (alreadyInstalled) return shaders.length();

            int installed = 0;
            for (int i = 0; i < shaders.length(); i++) {
                JSONObject item = shaders.optJSONObject(i);
                if (item == null) continue;
                String rel = item.optString("path", "");
                if (!isSafeRelativePath(rel) || !rel.endsWith(".spv")) continue;
                byte[] spv = readAssetBytes(c.getAssets(), ASSET_ROOT + "/" + rel);
                if (spv == null) continue;
                if (verifySpirvFraming(spv) != null) continue;
                File out = new File(destRoot, rel);
                writeAtomicBytes(out, spv);
                installed++;
            }
            writeAtomicBytes(new File(destRoot, "manifest.json"),
                    assetManifestRaw.getBytes(StandardCharsets.UTF_8));
            saveStamp(c, version, installed, readImportedCount(c));
            Log.i(TAG, "ShaderPackManager: installed bundled core SPIR-V pack v"
                    + version + " (" + installed + " modules)");
            return installed;
        } catch (Exception e) {
            Log.w(TAG, "ShaderPackManager: unable to unpack core SPIR-V assets", e);
            return 0;
        }
    }

    /** Wipes user shader overrides and reinstalls the bundled Core SPIR-V Shader Pack. */
    static int resetToBundledCore(Context c) {
        File root = shadersRoot(c);
        deleteChildren(root);
        root.mkdirs();
        saveStamp(c, "", 0, 0);
        return ensureCorePackInstalled(c);
    }

    /**
     * Imports a user shader pack (.zip containing tier1/tier2/common .spv files, or a single .spv
     * binary) from a SAF document URI. Rejects unsafe paths and invalid SPIR-V framing.
     */
    static ImportResult importShaderPack(Context c, Uri uri) throws IOException {
        if (uri == null) throw new IOException("No shader pack selected");
        ensureCorePackInstalled(c);
        File destRoot = shadersRoot(c);
        destRoot.mkdirs();
        String destCanonical = destRoot.getCanonicalPath();
        String displayName = queryDisplayName(c, uri);
        String lowName = displayName.toLowerCase(Locale.ROOT);

        byte[] rawBytes;
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("Unable to open selected shader file");
            rawBytes = readBounded(in, MAX_PACK_BYTES);
        }

        // Single .spv module import (magic 0x07230203 little-endian: 03 02 23 07)
        if (lowName.endsWith(".spv") || looksLikeSpirv(rawBytes)) {
            String err = verifySpirvFraming(rawBytes);
            if (err != null) {
                throw new IOException("Invalid SPIR-V module: " + err);
            }
            String safeName = sanitizeLeafName(displayName);
            if (!safeName.endsWith(".spv")) safeName = safeName + ".frag.spv";
            File target = new File(new File(destRoot, "common"), safeName);
            writeAtomicBytes(target, rawBytes);
            int prevImported = readImportedCount(c);
            saveStamp(c, readPackVersion(c), readBundledCount(c), prevImported + 1);
            return new ImportResult(1, 0, "Installed " + safeName + " into common/");
        }

        // ZIP shader pack import with strict Zip-Slip + SPIR-V framing validation
        int installed = 0;
        int rejected = 0;
        int entries = 0;
        long totalBytes = 0;
        try (InputStream raw = c.getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("Unable to open shader pack archive");
            try (ZipInputStream zis = new ZipInputStream(raw)) {
                for (ZipEntry ze; (ze = zis.getNextEntry()) != null; ) {
                    entries++;
                    if (entries > MAX_ZIP_ENTRIES) {
                        throw new IOException("Shader pack archive exceeds entry limit");
                    }
                    String name = ze.getName();
                    if (ze.isDirectory()) {
                        zis.closeEntry();
                        continue;
                    }
                    if (!isSafeRelativePath(name)) {
                        throw new IOException("Unsafe path in shader archive: " + name);
                    }
                    if (!name.toLowerCase(Locale.ROOT).endsWith(".spv")) {
                        zis.closeEntry();
                        continue;
                    }
                    byte[] spv = readBounded(zis, 4L * 1024L * 1024L);
                    totalBytes += spv.length;
                    if (totalBytes > MAX_PACK_BYTES) {
                        throw new IOException("Shader pack exceeds 32 MiB limit");
                    }
                    String err = verifySpirvFraming(spv);
                    if (err != null) {
                        rejected++;
                        zis.closeEntry();
                        continue;
                    }
                    String targetRel = normalizeShaderTargetPath(name);
                    File target = new File(destRoot, targetRel);
                    String targetCanonical = target.getCanonicalPath();
                    if (!targetCanonical.startsWith(destCanonical + File.separator)) {
                        throw new IOException("Zip-Slip path rejected: " + name);
                    }
                    writeAtomicBytes(target, spv);
                    installed++;
                    zis.closeEntry();
                }
            }
        }
        if (installed == 0) {
            throw new IOException(rejected > 0
                    ? "All " + rejected + " .spv files failed SPIR-V binary validation"
                    : "No valid .spv shaders found in archive");
        }
        saveStamp(c, readPackVersion(c), readBundledCount(c), readImportedCount(c) + installed);
        return new ImportResult(installed, rejected,
                "Installed " + installed + " verified SPIR-V shader(s)"
                        + (rejected > 0 ? " (" + rejected + " invalid skipped)" : ""));
    }

    static PackSummary summary(Context c) {
        ensureCorePackInstalled(c);
        File root = shadersRoot(c);
        return new PackSummary(
                readPackVersion(c),
                readBundledCount(c),
                countSpvFiles(root),
                readImportedCount(c)
        );
    }

    /**
     * Strictly verifies SPIR-V binary framing (matches reims-vgpu shader_override.rs):
     *   - Byte length >= 20 and multiple of 4
     *   - Little-endian magic == 0x07230203
     *   - Bound (word 3) > 0, schema (word 4) == 0
     *   - Exact walk of all instruction word counts from word 5 to EOF with >= 4 instructions
     * Returns null on success or a human-readable reason string on failure.
     */
    static String verifySpirvFraming(byte[] data) {
        if (data == null || data.length < 20 || (data.length % 4) != 0) {
            return "invalid byte length";
        }
        int magic = readU32Le(data, 0);
        if (magic != SPIRV_MAGIC) {
            return String.format(Locale.US, "bad magic 0x%08x", magic);
        }
        int bound = readU32Le(data, 12);
        int schema = readU32Le(data, 16);
        if (bound == 0) return "zero ID bound";
        if (schema != 0) return "unsupported SPIR-V schema";

        int totalWords = data.length / 4;
        int idx = 5;
        int instCount = 0;
        while (idx < totalWords) {
            int headerWord = readU32Le(data, idx * 4);
            int wc = (headerWord >>> 16) & 0xFFFF;
            if (wc == 0 || idx + wc > totalWords) {
                return "truncated instruction at word " + idx;
            }
            idx += wc;
            instCount++;
        }
        if (instCount < 4) return "too few SPIR-V instructions";
        return null;
    }

    private static boolean looksLikeSpirv(byte[] data) {
        return data != null && data.length >= 20 && readU32Le(data, 0) == SPIRV_MAGIC;
    }

    private static int readU32Le(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static boolean isSafeRelativePath(String path) {
        return path != null && !path.isEmpty()
                && !path.startsWith("/") && !path.startsWith("\\")
                && !path.contains("..") && !path.contains("\\");
    }

    private static String normalizeShaderTargetPath(String zipName) {
        String clean = zipName;
        if (clean.startsWith("./")) clean = clean.substring(2);
        if (clean.startsWith("tier1/") || clean.startsWith("tier2/")
                || clean.startsWith("tier3/") || clean.startsWith("common/")) {
            return clean;
        }
        String leaf = sanitizeLeafName(clean);
        return "common/" + leaf;
    }

    private static String sanitizeLeafName(String name) {
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        String leaf = slash >= 0 ? name.substring(slash + 1) : name;
        leaf = leaf.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (leaf.isEmpty() || leaf.equals(".") || leaf.equals("..")) leaf = "override.frag.spv";
        return leaf;
    }

    private static String queryDisplayName(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri,
                new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                String n = cur.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) { }
        String last = uri.getLastPathSegment();
        return last != null ? last : "shader_pack.zip";
    }

    /** Installed override modules on disk, whether or not replacement is enabled. */
    static int installedCount(Context c) {
        return countSpvFiles(shadersRoot(c));
    }

    private static int countSpvFiles(File dir) {
        if (dir == null || !dir.exists()) return 0;
        if (dir.isFile()) return dir.getName().endsWith(".spv") ? 1 : 0;
        File[] children = dir.listFiles();
        if (children == null) return 0;
        int n = 0;
        for (File ch : children) n += countSpvFiles(ch);
        return n;
    }

    private static String readPackVersion(Context c) {
        try {
            File f = stampFile(c);
            if (f.isFile()) return new JSONObject(readUtf8(f)).optString("packVersion", "1.0.0");
        } catch (Exception ignored) { }
        return "1.0.0";
    }

    private static int readBundledCount(Context c) {
        try {
            File f = stampFile(c);
            if (f.isFile()) return new JSONObject(readUtf8(f)).optInt("bundledCount", 0);
        } catch (Exception ignored) { }
        return 0;
    }

    private static int readImportedCount(Context c) {
        try {
            File f = stampFile(c);
            if (f.isFile()) return new JSONObject(readUtf8(f)).optInt("importedCount", 0);
        } catch (Exception ignored) { }
        return 0;
    }

    private static void saveStamp(Context c, String version, int bundled, int imported) {
        try {
            JSONObject o = new JSONObject();
            o.put("packVersion", version);
            o.put("bundledCount", bundled);
            o.put("importedCount", imported);
            writeAtomicBytes(stampFile(c), o.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    private static String readAssetUtf8(AssetManager am, String path) {
        byte[] b = readAssetBytes(am, path);
        return b != null ? new String(b, StandardCharsets.UTF_8) : null;
    }

    private static byte[] readAssetBytes(AssetManager am, String path) {
        try (InputStream in = am.open(path)) {
            return readBounded(in, 4L * 1024L * 1024L);
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] readBounded(InputStream in, long maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        long total = 0;
        for (int n; (n = in.read(buf)) > 0; ) {
            total += n;
            if (total > maxBytes) throw new IOException("File exceeds size limit");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static String readUtf8(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return new String(readBounded(in, 1024L * 1024L), StandardCharsets.UTF_8);
        }
    }

    private static void writeAtomicBytes(File target, byte[] bytes) throws IOException {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(bytes);
            fos.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            throw new IOException("Unable to persist " + target.getName());
        }
    }

    private static void deleteChildren(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File ch : children) {
            if (ch.isDirectory()) deleteChildren(ch);
            ch.delete();
        }
    }
}
