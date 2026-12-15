package dev.idroid.panel;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Locale;

/**
 * Universal 4-axis hardware-adaptive profiler and user-configurable profile/settings store.
 * Probes GPU architecture/tier, total RAM, dynamic CPU big.LITTLE topology, and storage speed
 * at startup without hardcoding any single phone model.
 */
final class DeviceProfile {
    private static final String PREFS = "idroid_profile_v1";

    enum GpuTier {
        TIER_0_CPU(0, "Tier 0 · Software"),
        TIER_1_ENTRY(1, "Tier 1 · Mid-Range"),
        TIER_2_MID(2, "Tier 2 · Performance"),
        TIER_3_FLAGSHIP(3, "Tier 3 · Flagship");

        final int level;
        final String label;

        GpuTier(int level, String label) {
            this.level = level;
            this.label = label;
        }
    }

    enum RamTier {
        TIGHT_8GB("≤8 GB (Tight)"),
        BALANCED_12GB("10–12 GB (Balanced)"),
        HEADROOM_16GB("16+ GB (Headroom)");

        final String label;

        RamTier(String label) {
            this.label = label;
        }
    }

    enum Preset {
        AUTO("auto"),
        MALI_8GB_BALANCED("mali_8gb_balanced"),
        MAX_PERF_120HZ("max_perf_120hz"),
        BATTERY_ULTRALITE("battery_ultralite"),
        FLAGSHIP_NATIVE("flagship_native"),
        CPU_SAFE("cpu_safe"),
        CUSTOM("custom");

        final String id;

        Preset(String id) {
            this.id = id;
        }

        static Preset fromId(String id) {
            if (id == null) return AUTO;
            for (Preset p : values()) {
                if (p.id.equals(id)) return p;
            }
            return AUTO;
        }
    }

    // Modes for string options
    static final String GPU_AUTO = "auto";
    static final String GPU_VULKAN = "vulkan";
    static final String GPU_CPU = "cpu";

    static final String ATTACH_AUTO = "auto";
    static final String ATTACH_COPY = "copy";
    static final String ATTACH_FEEDBACK = "feedback";
    static final String ATTACH_SUBPASS = "subpass";

    static final String THERMAL_BALANCED = "balanced";
    static final String THERMAL_AGGRESSIVE = "aggressive";
    static final String THERMAL_OFF = "off";

    static final class HardwareInfo {
        final String deviceName;
        final String gpuRenderer;
        final String gpuVendor;
        final GpuTier gpuTier;
        final long ramMb;
        final RamTier ramTier;
        final int totalCores;
        final int perfCores;
        final int effCores;
        final boolean heterogeneousCpu;
        final boolean isAdreno740;
        final boolean isMali;

        HardwareInfo(String deviceName, String gpuRenderer, String gpuVendor, GpuTier gpuTier,
                     long ramMb, RamTier ramTier, int totalCores, int perfCores, int effCores,
                     boolean heterogeneousCpu, boolean isAdreno740, boolean isMali) {
            this.deviceName = deviceName;
            this.gpuRenderer = gpuRenderer;
            this.gpuVendor = gpuVendor;
            this.gpuTier = gpuTier;
            this.ramMb = ramMb;
            this.ramTier = ramTier;
            this.totalCores = totalCores;
            this.perfCores = perfCores;
            this.effCores = effCores;
            this.heterogeneousCpu = heterogeneousCpu;
            this.isAdreno740 = isAdreno740;
            this.isMali = isMali;
        }

        String cpuTopologySummary() {
            if (heterogeneousCpu) {
                return perfCores + " Perf + " + effCores + " Eff (" + totalCores + " cores)";
            }
            return totalCores + " cores (Symmetric)";
        }
    }

    static final class Config {
        Preset preset = Preset.AUTO;
        String gpuMode = GPU_AUTO;          // auto | vulkan | cpu
        float glassScale = 0.50f;           // 0.25 | 0.375 | 0.50 | 0.75 | 1.0
        boolean glassAdaptive = true;
        String attachmentMode = ATTACH_AUTO; // auto | copy | feedback | subpass
        boolean shaderReplace = true;
        boolean turnipLoader = false;
        String activeDriverId = DriverManager.STOCK_ID; // "stock" or imported DriverRecord.id
        int surfaceRamMib = 512;            // 256 | 512 | 1024
        int refreshCapHz = 60;              // 0 (auto) | 60 | 90 | 120
        boolean adpfEnabled = true;
        boolean vsyncEnabled = true;
        boolean afbcEnabled = true;
        boolean hwVideoDecode = true;       // Zero-copy AMediaCodec H.264/H.265 8-bit NV12
        int waitSpinUsOverride = -1;        // -1 = auto tier default, 0..200 = calibrated override
        String thermalPolicy = THERMAL_BALANCED; // balanced | aggressive | off
        boolean lowRamMode = true;
        boolean minimalServices = false;    // Tier-0.5 opt-in pruning (AssistiveTouch + Share Sheet)
        boolean nativeAaudio = true;        // Low-latency native AAudio SHM audio offload
        boolean affinityAuto = true;
        boolean statCacheEnabled = true;
        boolean fastLaunchEnabled = true;   // Resident dyld, fadvise prewarm, shared shm metadata & launch burst
        boolean patchOffsetCache = true;    // Persistent on-disk Mach-O tpidrro/tpidr offset sidecar cache
        boolean autoBakeShaders = true;     // Auto-bake .metallib shaders on IPA install & background idle
        boolean idlePsoPrewarm = true;      // Background idle Vulkan PSO pre-warming in gpu-host
        boolean bootSettingsIcon = true;
        boolean pinnedCornerPill = false;

        Config copy() {
            Config c = new Config();
            c.preset = preset;
            c.gpuMode = gpuMode;
            c.glassScale = glassScale;
            c.glassAdaptive = glassAdaptive;
            c.attachmentMode = attachmentMode;
            c.shaderReplace = shaderReplace;
            c.turnipLoader = turnipLoader;
            c.activeDriverId = activeDriverId;
            c.surfaceRamMib = surfaceRamMib;
            c.refreshCapHz = refreshCapHz;
            c.adpfEnabled = adpfEnabled;
            c.vsyncEnabled = vsyncEnabled;
            c.afbcEnabled = afbcEnabled;
            c.hwVideoDecode = hwVideoDecode;
            c.waitSpinUsOverride = waitSpinUsOverride;
            c.thermalPolicy = thermalPolicy;
            c.lowRamMode = lowRamMode;
            c.minimalServices = minimalServices;
            c.nativeAaudio = nativeAaudio;
            c.affinityAuto = affinityAuto;
            c.statCacheEnabled = statCacheEnabled;
            c.fastLaunchEnabled = fastLaunchEnabled;
            c.patchOffsetCache = patchOffsetCache;
            c.autoBakeShaders = autoBakeShaders;
            c.idlePsoPrewarm = idlePsoPrewarm;
            c.bootSettingsIcon = bootSettingsIcon;
            c.pinnedCornerPill = pinnedCornerPill;
            return c;
        }
    }

    private static volatile HardwareInfo cachedHardware;

    private DeviceProfile() { }

    static HardwareInfo probeHardware(Context c) {
        HardwareInfo existing = cachedHardware;
        if (existing != null) return existing;

        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String renderer = sp.getString("cached_gpu_renderer", "");
        String vendor = sp.getString("cached_gpu_vendor", "");
        if (renderer.isEmpty()) {
            String[] gl = queryEglGpu();
            renderer = gl[0];
            vendor = gl[1];
            if (!renderer.isEmpty()) {
                sp.edit().putString("cached_gpu_renderer", renderer)
                        .putString("cached_gpu_vendor", vendor).apply();
            }
        }
        if (renderer.isEmpty()) renderer = "Unknown GPU";
        if (vendor.isEmpty()) vendor = "Unknown";

        long ramBytes = Setup.totalMemory(c);
        long ramMb = ramBytes > 0 ? (ramBytes / (1024L * 1024L)) : 8192L;
        RamTier ramTier = ramMb <= 9216L ? RamTier.TIGHT_8GB
                : (ramMb <= 13312L ? RamTier.BALANCED_12GB : RamTier.HEADROOM_16GB);

        String lowR = renderer.toLowerCase(Locale.ROOT);
        String lowV = vendor.toLowerCase(Locale.ROOT);
        boolean isMali = lowR.contains("mali") || lowR.contains("immortalis") || lowV.contains("arm");
        boolean isAdreno = lowR.contains("adreno") || lowV.contains("qualcomm");
        boolean isAdreno740 = isAdreno && lowR.contains("740");
        GpuTier gpuTier = classifyGpuTier(lowR, isMali, isAdreno);

        int[] cpu = probeCpuTopology();
        String deviceName = Build.MANUFACTURER + " " + Build.MODEL;

        HardwareInfo info = new HardwareInfo(
                deviceName, renderer, vendor, gpuTier, ramMb, ramTier,
                cpu[0], cpu[1], cpu[2], cpu[3] != 0, isAdreno740, isMali
        );
        cachedHardware = info;
        return info;
    }

    private static GpuTier classifyGpuTier(String lowR, boolean isMali, boolean isAdreno) {
        if (lowR.contains("adreno") && (lowR.contains("840") || lowR.contains("830")
                || lowR.contains("750") || lowR.contains("740"))) {
            return GpuTier.TIER_3_FLAGSHIP;
        }
        if (lowR.contains("immortalis") || lowR.contains("g925") || lowR.contains("g720")) {
            return GpuTier.TIER_3_FLAGSHIP;
        }
        if (lowR.contains("g715") || lowR.contains("xclipse") || (isAdreno && lowR.contains("73"))) {
            return GpuTier.TIER_2_MID;
        }
        if (isMali || isAdreno || lowR.contains("powervr") || lowR.contains("maleoon") || lowR.contains("vulkan")) {
            return GpuTier.TIER_1_ENTRY;
        }
        return GpuTier.TIER_1_ENTRY;
    }

    /** Compute universal hardware-adaptive defaults for the given device. */
    static Config autoDefaults(HardwareInfo hw) {
        Config cfg = new Config();
        cfg.preset = Preset.AUTO;
        cfg.gpuMode = GPU_AUTO;
        cfg.shaderReplace = true;
        cfg.adpfEnabled = true;
        cfg.vsyncEnabled = true;
        cfg.afbcEnabled = true;
        cfg.affinityAuto = true;
        cfg.statCacheEnabled = true;
        cfg.fastLaunchEnabled = true;
        cfg.patchOffsetCache = true;
        cfg.autoBakeShaders = true;
        cfg.idlePsoPrewarm = true;
        cfg.bootSettingsIcon = true;
        cfg.pinnedCornerPill = false;
        cfg.thermalPolicy = THERMAL_BALANCED;
        cfg.turnipLoader = hw.isAdreno740;
        cfg.activeDriverId = DriverManager.STOCK_ID;
        cfg.hwVideoDecode = true;
        cfg.waitSpinUsOverride = -1;
        cfg.lowRamMode = hw.ramTier == RamTier.TIGHT_8GB;
        cfg.minimalServices = false;
        cfg.nativeAaudio = true;

        if (hw.gpuTier == GpuTier.TIER_3_FLAGSHIP && hw.ramTier != RamTier.TIGHT_8GB) {
            cfg.glassScale = 1.0f;
            cfg.glassAdaptive = true;
            cfg.attachmentMode = ATTACH_AUTO;
            cfg.surfaceRamMib = hw.ramTier == RamTier.HEADROOM_16GB ? 1024 : 512;
            cfg.refreshCapHz = 0;  // Adaptive ProMotion (boosts to 120 Hz on motion, steps down on idle/thermal)
        } else if (hw.gpuTier == GpuTier.TIER_2_MID) {
            cfg.glassScale = hw.ramTier == RamTier.TIGHT_8GB ? 0.50f : 0.75f;
            cfg.glassAdaptive = true;
            cfg.attachmentMode = ATTACH_AUTO;
            cfg.surfaceRamMib = hw.ramTier == RamTier.TIGHT_8GB ? 512 : 1024;
            cfg.refreshCapHz = 0;  // Adaptive ProMotion
        } else {
            // Tier 1 (e.g. Arm Mali-G610 MC4, 8 GB RAM): auto-select tile-image/ROAA/feedback-loop,
            // 384 MiB surface RAM ceiling to prevent Android LMK/zRAM thrashing, adaptive 120 Hz on touch.
            cfg.glassScale = 0.50f;
            cfg.glassAdaptive = true;
            cfg.attachmentMode = ATTACH_AUTO;
            cfg.surfaceRamMib = hw.ramTier == RamTier.TIGHT_8GB ? 384 : 768;
            cfg.refreshCapHz = 0;  // Adaptive ProMotion
        }
        return cfg;
    }

    static Config forPreset(Preset preset, HardwareInfo hw) {
        Config cfg = autoDefaults(hw);
        cfg.preset = preset;
        switch (preset) {
            case AUTO:
                return cfg;
            case MALI_8GB_BALANCED:
                cfg.gpuMode = GPU_VULKAN;
                cfg.glassScale = 0.50f;
                cfg.glassAdaptive = true;
                cfg.attachmentMode = ATTACH_AUTO;
                cfg.shaderReplace = true;
                cfg.surfaceRamMib = 384;
                cfg.refreshCapHz = 0;  // Adaptive ProMotion (boosts on touch, 60 Hz idle/warm)
                cfg.adpfEnabled = true;
                cfg.vsyncEnabled = true;
                cfg.afbcEnabled = true;
                cfg.thermalPolicy = THERMAL_BALANCED;
                cfg.lowRamMode = true;
                cfg.affinityAuto = true;
                cfg.statCacheEnabled = true;
                break;
            case MAX_PERF_120HZ:
                cfg.gpuMode = GPU_VULKAN;
                cfg.glassScale = hw.gpuTier == GpuTier.TIER_3_FLAGSHIP ? 1.0f : 0.50f;
                cfg.glassAdaptive = true;
                cfg.attachmentMode = ATTACH_AUTO;
                cfg.shaderReplace = true;
                cfg.surfaceRamMib = hw.ramTier == RamTier.TIGHT_8GB ? 512 : 1024;
                cfg.refreshCapHz = 120;
                cfg.adpfEnabled = true;
                cfg.vsyncEnabled = true;
                cfg.afbcEnabled = true;
                cfg.thermalPolicy = THERMAL_BALANCED;
                cfg.lowRamMode = hw.ramTier == RamTier.TIGHT_8GB;
                cfg.affinityAuto = true;
                cfg.statCacheEnabled = true;
                break;
            case BATTERY_ULTRALITE:
                cfg.gpuMode = GPU_AUTO;
                cfg.glassScale = 0.25f;
                cfg.glassAdaptive = true;
                cfg.attachmentMode = ATTACH_COPY;
                cfg.shaderReplace = true;
                cfg.surfaceRamMib = 256;
                cfg.refreshCapHz = 60;
                cfg.adpfEnabled = true;
                cfg.vsyncEnabled = true;
                cfg.afbcEnabled = true;
                cfg.thermalPolicy = THERMAL_AGGRESSIVE;
                cfg.lowRamMode = true;
                cfg.affinityAuto = true;
                cfg.statCacheEnabled = true;
                break;
            case FLAGSHIP_NATIVE:
                cfg.gpuMode = GPU_VULKAN;
                cfg.glassScale = 1.0f;
                cfg.glassAdaptive = false;
                cfg.attachmentMode = ATTACH_AUTO;
                cfg.shaderReplace = false;
                cfg.surfaceRamMib = 1024;
                cfg.refreshCapHz = 120;
                cfg.adpfEnabled = true;
                cfg.vsyncEnabled = true;
                cfg.afbcEnabled = true;
                cfg.thermalPolicy = THERMAL_BALANCED;
                cfg.lowRamMode = false;
                cfg.affinityAuto = true;
                cfg.statCacheEnabled = true;
                break;
            case CPU_SAFE:
                cfg.gpuMode = GPU_CPU;
                cfg.glassScale = 0.25f;
                cfg.glassAdaptive = false;
                cfg.attachmentMode = ATTACH_COPY;
                cfg.shaderReplace = false;
                cfg.surfaceRamMib = 256;
                cfg.refreshCapHz = 60;
                cfg.adpfEnabled = false;
                cfg.vsyncEnabled = true;
                cfg.afbcEnabled = false;
                cfg.thermalPolicy = THERMAL_BALANCED;
                cfg.lowRamMode = true;
                cfg.affinityAuto = true;
                cfg.statCacheEnabled = true;
                cfg.fastLaunchEnabled = true;
                cfg.patchOffsetCache = true;
                cfg.autoBakeShaders = false;
                cfg.idlePsoPrewarm = false;
                break;
            case CUSTOM:
            default:
                break;
        }
        return cfg;
    }

    static Config load(Context c) {
        HardwareInfo hw = probeHardware(c);
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Preset preset = Preset.fromId(sp.getString("preset", Preset.AUTO.id));
        if (preset != Preset.CUSTOM && !sp.getBoolean("initialized", false)) {
            return autoDefaults(hw);
        }
        Config def = forPreset(preset == Preset.CUSTOM ? Preset.AUTO : preset, hw);
        Config cfg = def.copy();
        cfg.preset = preset;
        if (preset == Preset.AUTO) {
            // Auto always derives hardware-tuned performance knobs dynamically, while preserving
            // user refresh-rate preference (60 / 90 / 120 / Adaptive) and UI/driver/cache preferences.
            cfg.refreshCapHz = sp.getInt("refresh_cap_hz", def.refreshCapHz);
            cfg.activeDriverId = sp.getString("active_driver_id", DriverManager.STOCK_ID);
            cfg.hwVideoDecode = sp.getBoolean("hw_video_decode", true);
            cfg.waitSpinUsOverride = sp.getInt("wait_spin_us_override", -1);
            cfg.fastLaunchEnabled = sp.getBoolean("fast_launch_enabled", true);
            cfg.patchOffsetCache = sp.getBoolean("patch_offset_cache", true);
            cfg.autoBakeShaders = sp.getBoolean("auto_bake_shaders", true);
            cfg.idlePsoPrewarm = sp.getBoolean("idle_pso_prewarm", true);
            cfg.bootSettingsIcon = sp.getBoolean("boot_settings_icon", true);
            cfg.pinnedCornerPill = sp.getBoolean("pinned_corner_pill", false);
            return cfg;
        }
        cfg.gpuMode = sp.getString("gpu_mode", def.gpuMode);
        cfg.glassScale = clampGlassScale(sp.getFloat("glass_scale", def.glassScale));
        cfg.glassAdaptive = sp.getBoolean("glass_adaptive", def.glassAdaptive);
        cfg.attachmentMode = sp.getString("attachment_mode", def.attachmentMode);
        cfg.shaderReplace = sp.getBoolean("shader_replace", def.shaderReplace);
        cfg.turnipLoader = sp.getBoolean("turnip_loader", def.turnipLoader);
        cfg.activeDriverId = sp.getString("active_driver_id", def.activeDriverId);
        cfg.surfaceRamMib = sp.getInt("surface_ram_mib", def.surfaceRamMib);
        cfg.refreshCapHz = sp.getInt("refresh_cap_hz", def.refreshCapHz);
        cfg.adpfEnabled = sp.getBoolean("adpf_enabled", def.adpfEnabled);
        cfg.vsyncEnabled = sp.getBoolean("vsync_enabled", def.vsyncEnabled);
        cfg.afbcEnabled = sp.getBoolean("afbc_enabled", def.afbcEnabled);
        cfg.hwVideoDecode = sp.getBoolean("hw_video_decode", def.hwVideoDecode);
        cfg.waitSpinUsOverride = sp.getInt("wait_spin_us_override", def.waitSpinUsOverride);
        cfg.thermalPolicy = sp.getString("thermal_policy", def.thermalPolicy);
        cfg.lowRamMode = sp.getBoolean("low_ram_mode", def.lowRamMode);
        cfg.minimalServices = sp.getBoolean("minimal_services", def.minimalServices);
        cfg.nativeAaudio = sp.getBoolean("native_aaudio", def.nativeAaudio);
        cfg.affinityAuto = sp.getBoolean("affinity_auto", def.affinityAuto);
        cfg.statCacheEnabled = sp.getBoolean("stat_cache_enabled", def.statCacheEnabled);
        cfg.fastLaunchEnabled = sp.getBoolean("fast_launch_enabled", def.fastLaunchEnabled);
        cfg.patchOffsetCache = sp.getBoolean("patch_offset_cache", def.patchOffsetCache);
        cfg.autoBakeShaders = sp.getBoolean("auto_bake_shaders", def.autoBakeShaders);
        cfg.idlePsoPrewarm = sp.getBoolean("idle_pso_prewarm", def.idlePsoPrewarm);
        cfg.bootSettingsIcon = sp.getBoolean("boot_settings_icon", true);
        cfg.pinnedCornerPill = sp.getBoolean("pinned_corner_pill", false);
        return cfg;
    }

    /** Whether this hardware/config class defaults to the 2x guest display. */
    static boolean prefer2x(Config cfg, HardwareInfo hw) {
        return cfg.lowRamMode || hw.gpuTier == GpuTier.TIER_1_ENTRY || GPU_CPU.equals(cfg.gpuMode);
    }

    /**
     * The effective phone display for the next boot, resolved exactly as Kernel
     * resolves it (before any ikernel.args override): Settings shows this, so a
     * fresh Tier 1 install displays the 2x it will actually boot at.
     */
    static PhoneDisplay effectivePhoneDisplay(Context c, Config cfg) {
        SharedPreferences prefs = c.getSharedPreferences(PhoneDisplay.PREFS, Context.MODE_PRIVATE);
        Integer stored = prefs.contains(PhoneDisplay.SCALE)
                ? prefs.getInt(PhoneDisplay.SCALE, PhoneDisplay.AUTO) : null;
        boolean saving = false;
        if (stored != null && stored == PhoneDisplay.AUTO) {
            android.os.PowerManager power = c.getSystemService(android.os.PowerManager.class);
            saving = power != null && power.isPowerSaveMode();
        }
        android.hardware.display.DisplayManager dm =
                c.getSystemService(android.hardware.display.DisplayManager.class);
        android.view.Display d = dm == null ? null
                : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
        android.view.Display.Mode mode = d == null ? null : d.getMode();
        int w = mode == null ? 0 : mode.getPhysicalWidth();
        int h = mode == null ? 0 : mode.getPhysicalHeight();
        return PhoneDisplay.resolve(prefs.getInt(PhoneDisplay.WIDTH, 390), stored,
                prefer2x(cfg, probeHardware(c)), saving, Math.min(w, h), Math.max(w, h));
    }

    /** Persisted preferences Auto preserves over its hardware defaults (plan 3.3). */
    static String autoOverrides(Context c) {
        SharedPreferences sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String[] keys = {"refresh_cap_hz", "active_driver_id", "hw_video_decode",
                "wait_spin_us_override", "fast_launch_enabled", "patch_offset_cache",
                "auto_bake_shaders", "idle_pso_prewarm", "boot_settings_icon", "pinned_corner_pill"};
        StringBuilder sb = new StringBuilder();
        for (String key : keys) {
            if (!sp.contains(key)) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(key).append('=').append(sp.getAll().get(key));
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }

    static void save(Context c, Config cfg) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("initialized", true)
                .putString("preset", cfg.preset.id)
                .putString("gpu_mode", cfg.gpuMode)
                .putFloat("glass_scale", clampGlassScale(cfg.glassScale))
                .putBoolean("glass_adaptive", cfg.glassAdaptive)
                .putString("attachment_mode", cfg.attachmentMode)
                .putBoolean("shader_replace", cfg.shaderReplace)
                .putBoolean("turnip_loader", cfg.turnipLoader)
                .putString("active_driver_id", cfg.activeDriverId != null ? cfg.activeDriverId : DriverManager.STOCK_ID)
                .putInt("surface_ram_mib", cfg.surfaceRamMib)
                .putInt("refresh_cap_hz", cfg.refreshCapHz)
                .putBoolean("adpf_enabled", cfg.adpfEnabled)
                .putBoolean("vsync_enabled", cfg.vsyncEnabled)
                .putBoolean("afbc_enabled", cfg.afbcEnabled)
                .putBoolean("hw_video_decode", cfg.hwVideoDecode)
                .putInt("wait_spin_us_override", cfg.waitSpinUsOverride)
                .putString("thermal_policy", cfg.thermalPolicy)
                .putBoolean("low_ram_mode", cfg.lowRamMode)
                .putBoolean("minimal_services", cfg.minimalServices)
                .putBoolean("native_aaudio", cfg.nativeAaudio)
                .putBoolean("affinity_auto", cfg.affinityAuto)
                .putBoolean("stat_cache_enabled", cfg.statCacheEnabled)
                .putBoolean("fast_launch_enabled", cfg.fastLaunchEnabled)
                .putBoolean("patch_offset_cache", cfg.patchOffsetCache)
                .putBoolean("auto_bake_shaders", cfg.autoBakeShaders)
                .putBoolean("idle_pso_prewarm", cfg.idlePsoPrewarm)
                .putBoolean("boot_settings_icon", cfg.bootSettingsIcon)
                .putBoolean("pinned_corner_pill", cfg.pinnedCornerPill)
                .apply();
    }

    static float clampGlassScale(float v) {
        return Math.max(0.25f, Math.min(1.0f, v));
    }

    static int thermalPolicyCode(String policy) {
        if (THERMAL_OFF.equals(policy)) return 0;
        if (THERMAL_AGGRESSIVE.equals(policy)) return 2;
        return 1;
    }

    static File gpuCacheDir(Context c) {
        return new File(Kernel.home(c), "gpu/cache");
    }

    static File patchCacheDir(Context c) {
        return new File(Kernel.home(c), "cache/macho-patches.v1");
    }

    static File shadersOverrideDir(Context c) {
        return new File(Kernel.home(c), "gpu/shaders");
    }

    static long cacheSizeBytes(Context c) {
        return dirSize(gpuCacheDir(c));
    }

    static long patchCacheSizeBytes(Context c) {
        return dirSize(patchCacheDir(c));
    }

    static int patchCacheCount(Context c) {
        File dir = patchCacheDir(c);
        if (!dir.isDirectory()) return 0;
        File[] files = dir.listFiles();
        if (files == null) return 0;
        int n = 0;
        for (File f : files) {
            if (f.isFile() && f.getName().endsWith(".tpc")) n++;
        }
        return n;
    }

    static long clearShaderCache(Context c) {
        File cache = gpuCacheDir(c);
        long freed = dirSize(cache);
        deleteChildren(cache);
        return freed;
    }

    static long clearLaunchCaches(Context c) {
        long freed = 0;
        File patchDir = patchCacheDir(c);
        freed += dirSize(patchDir);
        deleteChildren(patchDir);

        File bakedIndex = new File(gpuCacheDir(c), "baked-index.json");
        if (bakedIndex.exists()) {
            freed += bakedIndex.length();
            bakedIndex.delete();
        }
        File prewarmStatus = new File(gpuCacheDir(c), "prewarm-status.json");
        if (prewarmStatus.exists()) {
            freed += prewarmStatus.length();
            prewarmStatus.delete();
        }
        freed += GuestFiles.clearBootStamps(c);
        return freed;
    }

    static File quarantineFile(Context c) {
        return new File(gpuCacheDir(c), "warm-bad.txt");
    }

    static File drawnPipelinesFile(Context c) {
        return new File(gpuCacheDir(c), "drawn-pipelines.txt");
    }

    static File deviceProfileJsonFile(Context c) {
        return new File(gpuCacheDir(c), "device-profile.json");
    }

    static File calibrationFile(Context c) {
        return new File(gpuCacheDir(c), "calibration-override.json");
    }

    static String applyCalibrationJson(Context c, String rawJson) throws Exception {
        org.json.JSONObject obj = new org.json.JSONObject(rawJson);
        Config cfg = load(c);
        boolean changed = false;
        if (obj.has("glass_scale")) {
            cfg.glassScale = clampGlassScale((float) obj.optDouble("glass_scale", cfg.glassScale));
            changed = true;
        }
        if (obj.has("refresh_cap_hz")) {
            int hz = obj.optInt("refresh_cap_hz", cfg.refreshCapHz);
            if (hz == 0 || hz == 60 || hz == 90 || hz == 120) {
                cfg.refreshCapHz = hz;
                changed = true;
            }
        }
        if (obj.has("thermal_policy")) {
            String pol = obj.optString("thermal_policy", cfg.thermalPolicy);
            if (THERMAL_BALANCED.equals(pol) || THERMAL_AGGRESSIVE.equals(pol) || THERMAL_OFF.equals(pol)) {
                cfg.thermalPolicy = pol;
                changed = true;
            }
        }
        if (obj.has("wait_spin_us")) {
            int spin = obj.optInt("wait_spin_us", -1);
            if (spin >= 0 && spin <= 200) {
                cfg.waitSpinUsOverride = spin;
                changed = true;
            }
        }
        if (obj.has("hw_video_decode")) {
            cfg.hwVideoDecode = obj.optBoolean("hw_video_decode", cfg.hwVideoDecode);
            changed = true;
        }
        if (!changed) {
            throw new IllegalArgumentException("Calibration JSON contains no recognized tuning keys");
        }
        cfg.preset = Preset.CUSTOM;
        save(c, cfg);
        File target = calibrationFile(c);
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(target.getPath() + ".tmp");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
            fos.write(obj.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            fos.getFD().sync();
        }
        tmp.renameTo(target);
        return String.format(Locale.US, "Glass %.3fx · %s · Spin %s · Thermal %s",
                cfg.glassScale,
                cfg.refreshCapHz == 0 ? "Auto Hz" : (cfg.refreshCapHz + " Hz"),
                cfg.waitSpinUsOverride >= 0 ? (cfg.waitSpinUsOverride + "us") : "Auto",
                cfg.thermalPolicy);
    }

    static String readCalibrationSummary(Context c) {
        File f = calibrationFile(c);
        if (!f.exists() || f.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            for (String line; (line = r.readLine()) != null; ) {
                sb.append(line).append('\n');
                if (sb.length() > 2048) break;
            }
        } catch (Exception ignored) {
            return "";
        }
        return sb.toString().trim();
    }

    static int warmBadCount(Context c) {
        return countNonEmptyLines(quarantineFile(c));
    }

    static int drawnPipelinesCount(Context c) {
        return countNonEmptyLines(drawnPipelinesFile(c));
    }

    static int clearQuarantine(Context c) {
        File q = quarantineFile(c);
        int count = countNonEmptyLines(q);
        if (q.exists()) q.delete();
        return count;
    }

    static String readDeviceProfileSummary(Context c) {
        File f = deviceProfileJsonFile(c);
        if (!f.exists() || f.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            for (String line; (line = r.readLine()) != null; ) {
                sb.append(line).append('\n');
                if (sb.length() > 4096) break;
            }
        } catch (Exception ignored) {
            return "";
        }
        return sb.toString().trim();
    }

    private static int countNonEmptyLines(File f) {
        if (f == null || !f.exists() || !f.isFile()) return 0;
        int n = 0;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            for (String line; (line = r.readLine()) != null; ) {
                if (!line.trim().isEmpty()) n++;
            }
        } catch (Exception ignored) {
            return 0;
        }
        return n;
    }

    /**
     * Which packaged components this install actually carries, as name=present|missing pairs:
     * the native libraries the boot and GPU paths execute, plus the guest Metal bundle asset.
     * A build can package without some of them; the summary must say so instead of implying
     * a GPU refusal (plan 2.3). Availability only: no paths, hashes, or user data.
     */
    static String componentAvailability(Context c) {
        String[] libs = {"libikernel.so", "libidroidpanel.so", "libidroidrelay.so", "libgpuhost.so",
                "libreims_vgpu.so", "libreims_vgpu_compile.so", "libidroid_vulkan.so",
                "libvulkan_freedreno.so", "libvulkan_panfrost.so"};
        String dir = c.getApplicationInfo().nativeLibraryDir;
        StringBuilder sb = new StringBuilder();
        for (String lib : libs) {
            if (sb.length() > 0) sb.append(',');
            sb.append(lib).append('=').append(dir != null && new File(dir, lib).isFile() ? "present" : "missing");
        }
        boolean bundle;
        try {
            String[] entries = c.getAssets().list("gpu/reims-graphics.bundle");
            bundle = entries != null && entries.length > 0;
        } catch (Exception e) {
            bundle = false;
        }
        sb.append(",reims-graphics.bundle=").append(bundle ? "present" : "missing");
        sb.append(",variant=").append(apkVariant(c));
        return sb.toString();
    }

    /** Build variant from the packaged component manifest; reduced builds say so. */
    static String apkVariant(Context c) {
        try (java.io.InputStream in = c.getAssets().open("component-manifest.txt")) {
            byte[] bytes = new byte[4096];
            int n = in.read(bytes);
            String text = new String(bytes, 0, Math.max(0, n), java.nio.charset.StandardCharsets.UTF_8);
            for (String line : text.split("\n"))
                if (line.startsWith("variant=")) return line.substring("variant=".length()).trim();
        } catch (Exception ignored) { }
        return "unknown";
    }

    static String primaryAbi() {
        String[] abis = Build.SUPPORTED_ABIS;
        return abis != null && abis.length > 0 ? abis[0] : null;
    }

    static String diagnosticReport(Context c) {
        HardwareInfo hw = probeHardware(c);
        Config cfg = load(c);
        StringBuilder sb = new StringBuilder();
        sb.append("A droid Diagnostic Report\n");
        sb.append("Package: ").append(c.getPackageName())
                .append(" | ABI: ").append(primaryAbi()).append("\n");
        sb.append("Components: ").append(componentAvailability(c)).append("\n");
        sb.append("Device: ").append(hw.deviceName).append(" (Android ").append(Build.VERSION.RELEASE)
                .append(" / API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("GPU: ").append(hw.gpuRenderer).append(" [").append(hw.gpuVendor).append("] -> ")
                .append(hw.gpuTier.label).append("\n");
        sb.append("RAM: ").append(hw.ramMb).append(" MB -> ").append(hw.ramTier.label).append("\n");
        sb.append("CPU: ").append(hw.cpuTopologySummary()).append("\n");
        sb.append("Active Profile: ").append(cfg.preset.id).append("\n");
        if (cfg.preset == Preset.AUTO)
            sb.append("Auto persisted overrides: ").append(autoOverrides(c)).append("\n");
        PhoneDisplay display = effectivePhoneDisplay(c, cfg);
        sb.append("Guest display: requested_quality=")
                .append(display.quality == PhoneDisplay.AUTO ? "auto" : display.quality + "x")
                .append(display.storedQuality ? " (stored)" : " (device default)")
                .append(" effective=").append(display.spec())
                .append(" points=").append(display.points)
                .append(" pixels=").append(display.mode()).append("\n");
        int effectiveHz = Gpu.effectiveGuestHz(c, cfg);
        sb.append("Guest refresh: requested_cap=")
                .append(cfg.refreshCapHz == 0 ? "adaptive" : cfg.refreshCapHz + " Hz")
                .append(" refresh_mode_limit=").append(Gpu.RefreshMode.current(c).hz)
                .append(" effective_next_boot_hz=")
                .append(effectiveHz > 0 ? effectiveHz : "unknown").append("\n");
        sb.append("GPU Mode: ").append(cfg.gpuMode)
                .append(" | Glass: ").append(String.format(Locale.US, "%.3fx", cfg.glassScale))
                .append(cfg.glassAdaptive ? " (adaptive)" : " (fixed)")
                .append(" | Attach: ").append(cfg.attachmentMode)
                .append(" | Surface RAM: ").append(cfg.surfaceRamMib).append(" MiB\n");
        sb.append("Display: ").append(cfg.refreshCapHz == 0 ? "Auto" : (cfg.refreshCapHz + " Hz"))
                .append(" | VSync: ").append(cfg.vsyncEnabled)
                .append(" | ADPF: ").append(cfg.adpfEnabled)
                .append(" | AFBC: ").append(cfg.afbcEnabled)
                .append(" | HwVideo: ").append(cfg.hwVideoDecode)
                .append(" | Driver: ").append(cfg.activeDriverId)
                .append(" | NativeAAudio: ").append(cfg.nativeAaudio)
                .append(" | Thermal: ").append(cfg.thermalPolicy).append("\n");
        sb.append("Kernel: Low-RAM=").append(cfg.lowRamMode)
                .append(" | MinimalServices=").append(cfg.minimalServices)
                .append(" | Affinity=").append(cfg.affinityAuto ? "auto" : "off")
                .append(" | StatCache=").append(cfg.statCacheEnabled)
                .append(" | FastLaunch=").append(cfg.fastLaunchEnabled)
                .append(" | PatchCache=").append(patchCacheCount(c)).append(" (")
                .append(Setup.bytes(patchCacheSizeBytes(c))).append(")")
                .append(" | AutoBake=").append(cfg.autoBakeShaders)
                .append(" | IdlePrewarm=").append(cfg.idlePsoPrewarm)
                .append(" | ShaderCache=").append(Setup.bytes(cacheSizeBytes(c)))
                .append(" | DrawnPipelines=").append(drawnPipelinesCount(c))
                .append(" | Quarantined=").append(warmBadCount(c)).append("\n");
        String vkProfile = readDeviceProfileSummary(c);
        if (!vkProfile.isEmpty()) {
            sb.append("\ngpu-host device-profile.json:\n").append(vkProfile).append("\n");
        }
        return sb.toString();
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        File[] children = f.listFiles();
        if (children == null) return 0;
        long sum = 0;
        for (File ch : children) sum += dirSize(ch);
        return sum;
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

    private static int[] probeCpuTopology() {
        int total = Math.max(1, Runtime.getRuntime().availableProcessors());
        long[] scores = new long[total];
        long max = 0, min = Long.MAX_VALUE;
        for (int i = 0; i < total; i++) {
            long s = readSysfsLong("/sys/devices/system/cpu/cpu" + i + "/cpu_capacity");
            if (s <= 0) {
                s = readSysfsLong("/sys/devices/system/cpu/cpu" + i + "/cpufreq/cpuinfo_max_freq");
            }
            if (s <= 0) s = 1000;
            scores[i] = s;
            if (s > max) max = s;
            if (s < min) min = s;
        }
        // All-Big SoC guard (e.g., Dimensity 9300/9400): if min_score >= 80% of max_score,
        // treat the cluster as symmetric rather than pinning threads to a subset of cores.
        boolean hetero = max > 0 && min < Long.MAX_VALUE && (min * 100L) < (max * 80L);
        int perf = 0, eff = 0;
        if (hetero) {
            long threshold = (max * 70L) / 100L;
            for (long s : scores) {
                if (s >= threshold) perf++;
                else eff++;
            }
        } else {
            perf = total;
        }
        return new int[] {total, perf, eff, hetero ? 1 : 0};
    }

    private static long readSysfsLong(String path) {
        File f = new File(path);
        if (!f.canRead()) return -1;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line = r.readLine();
            if (line == null) return -1;
            return Long.parseLong(line.trim());
        } catch (Exception ignored) {
            return -1;
        }
    }

    /**
     * Lightweight offscreen 1x1 EGL query to read GL_RENDERER & GL_VENDOR cleanly.
     *
     * CRITICAL: Never call EGL14.eglTerminate(EGL_DEFAULT_DISPLAY) on Android — that display
     * handle is process-wide and shared with HWUI's RenderThread. Terminating it destroys HWUI's
     * active EGL state and crashes the app immediately on Mali/Valhall and Adreno drivers.
     */
    private static String[] queryEglGpu() {
        EGLDisplay prevDisplay = EGL14.EGL_NO_DISPLAY;
        EGLSurface prevDraw = EGL14.EGL_NO_SURFACE;
        EGLSurface prevRead = EGL14.EGL_NO_SURFACE;
        EGLContext prevCtx = EGL14.EGL_NO_CONTEXT;
        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        EGLSurface surf = EGL14.EGL_NO_SURFACE;
        boolean madeCurrent = false;
        try {
            prevDisplay = EGL14.eglGetCurrentDisplay();
            prevDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW);
            prevRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ);
            prevCtx = EGL14.eglGetCurrentContext();

            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (dpy == null || dpy == EGL14.EGL_NO_DISPLAY) return new String[] {"", ""};
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return new String[] {"", ""};
            int[] cfgAttribs = {
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE
            };
            EGLConfig[] cfgs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(dpy, cfgAttribs, 0, cfgs, 0, 1, num, 0)
                    || num[0] == 0 || cfgs[0] == null) {
                return new String[] {"", ""};
            }
            int[] pbufAttribs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
            surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], pbufAttribs, 0);
            int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (surf == null || surf == EGL14.EGL_NO_SURFACE
                    || ctx == null || ctx == EGL14.EGL_NO_CONTEXT) {
                return new String[] {"", ""};
            }
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) return new String[] {"", ""};
            madeCurrent = true;
            String renderer = GLES20.glGetString(GLES20.GL_RENDERER);
            String vendor = GLES20.glGetString(GLES20.GL_VENDOR);
            return new String[] {renderer != null ? renderer : "", vendor != null ? vendor : ""};
        } catch (Throwable ignored) {
            return new String[] {"", ""};
        } finally {
            try {
                if (madeCurrent && dpy != null && dpy != EGL14.EGL_NO_DISPLAY) {
                    if (prevDisplay != null && prevDisplay != EGL14.EGL_NO_DISPLAY
                            && prevCtx != null && prevCtx != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglMakeCurrent(prevDisplay, prevDraw, prevRead, prevCtx);
                    } else {
                        EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    }
                }
                if (dpy != null && dpy != EGL14.EGL_NO_DISPLAY) {
                    if (surf != null && surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                    if (ctx != null && ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                }
            } catch (Throwable ignored) { }
        }
    }
}
