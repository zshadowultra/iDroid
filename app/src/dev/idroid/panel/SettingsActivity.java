package dev.idroid.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * In-app Settings & Profiles screen for iDroid.
 * Exposes universal hardware-adaptive Auto detection, 5 curated device presets, and full
 * granular control over Vulkan/Liquid Glass, Display/VSync/ADPF/AFBC, Kernel/Memory/Caching,
 * boot-time Settings icon preferences, and live host/kernel logs.
 */
public final class SettingsActivity extends Activity {
    private static final int BG = 0xFF000000;
    private static final int CARD = 0xFF141715;
    private static final int CARD_STROKE = 0xFF252A27;
    private static final int PILL_OFF = 0xFF1F2421;
    private static final int EMERALD = 0xFF3DDC84;
    private static final int TEXT_PRIMARY = 0xFFF5F5F7;
    private static final int TEXT_SECONDARY = 0xFF9EA6A0;
    private static final int AMBER = 0xFFFFB340;
    private static final int RED = 0xFFFF453A;

    private static final int REQ_IMPORT_DRIVER = 301;
    private static final int REQ_IMPORT_SHADER_PACK = 302;
    private static final int REQ_IMPORT_CALIBRATION = 303;

    private DeviceProfile.HardwareInfo hw;
    private DeviceProfile.Config cfg;
    private LinearLayout content;
    private TextView logView;
    private String activeLogFile = "gpu-host.log";
    private TextView flPatchValue;
    private TextView flBakedValue;
    private TextView flPsoValue;
    private TextView flStatusValue;
    private Button flBakeBtn;
    private Button flClearBtn;
    private boolean manualBakePendingToast;

    private final ShaderBaker.Listener bakerListener = metrics -> runOnUiThread(() -> {
        updateFastLaunchViews(metrics);
        if (manualBakePendingToast && !metrics.running) {
            manualBakePendingToast = false;
            if (metrics.state == ShaderBaker.State.PAUSED_THERMAL) {
                Toast.makeText(this, R.string.setting_bake_paused_thermal, Toast.LENGTH_SHORT).show();
            } else if (metrics.state == ShaderBaker.State.READY) {
                Toast.makeText(this,
                        getString(R.string.setting_bake_done, metrics.patchCacheEntries, metrics.bakedShaderCount),
                        Toast.LENGTH_SHORT).show();
            }
        }
    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);

        DriverManager.checkAndRollbackIfCrashed(this);
        ShaderPackManager.ensureCorePackInstalled(this);
        hw = DeviceProfile.probeHardware(this);
        cfg = DeviceProfile.load(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int bottom = insets.getSystemWindowInsetBottom();
            v.setPadding(0, top, 0, bottom);
            return insets;
        });

        // Top app bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(12), dp(8), dp(16), dp(8));

        Button backBtn = new Button(this);
        backBtn.setText("←");
        backBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        backBtn.setTextColor(TEXT_PRIMARY);
        backBtn.setBackgroundColor(Color.TRANSPARENT);
        backBtn.setMinWidth(dp(48));
        backBtn.setMinimumWidth(dp(48));
        backBtn.setMinHeight(dp(48));
        backBtn.setMinimumHeight(dp(48));
        backBtn.setContentDescription(getString(R.string.back));
        backBtn.setOnClickListener(v -> finish());
        topBar.addView(backBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));

        TextView titleView = new TextView(this);
        titleView.setText(R.string.settings_title);
        titleView.setTextColor(TEXT_PRIMARY);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setPadding(dp(8), 0, dp(8), 0);
        topBar.addView(titleView, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView thermalChip = buildThermalChip();
        topBar.addView(thermalChip);
        root.addView(topBar);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(24));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Sticky bottom action bar: Reset to Auto + Apply & Restart iOS
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setBackgroundColor(0xFF0A0C0B);
        footer.setPadding(dp(16), dp(12), dp(16), dp(12));

        Button resetBtn = pillButton(getString(R.string.settings_reset_auto), false, v -> {
            cfg = DeviceProfile.autoDefaults(hw);
            DeviceProfile.save(this, cfg);
            applyLiveNativeTuning();
            rebuildContent();
            Toast.makeText(this, R.string.settings_reset_done, Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(48));
        resetLp.rightMargin = dp(10);
        footer.addView(resetBtn, resetLp);

        Button applyBtn = pillButton(getString(R.string.settings_apply_restart), true, v -> applyAndRestart());
        applyBtn.setTypeface(Typeface.DEFAULT_BOLD);
        footer.addView(applyBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));
        root.addView(footer);

        setContentView(root);
        ShaderBaker.addListener(bakerListener);
        rebuildContent();
    }

    @Override
    protected void onDestroy() {
        ShaderBaker.removeListener(bakerListener);
        super.onDestroy();
    }

    private TextView buildThermalChip() {
        int thermal = DisplayLink.thermalStatus();
        String text;
        int color;
        if (thermal <= 0) {
            text = "Cool";
            color = EMERALD;
        } else if (thermal <= 2) {
            text = "Warm";
            color = AMBER;
        } else {
            text = "Hot";
            color = RED;
        }
        TextView chip = new TextView(this);
        chip.setText("● " + text);
        chip.setTextColor(color);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        chip.setTypeface(Typeface.DEFAULT_BOLD);
        chip.setPadding(dp(10), dp(6), dp(10), dp(6));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), color);
        chip.setBackground(bg);
        return chip;
    }

    private void rebuildContent() {
        content.removeAllViews();

        // 1. Live 4-Axis Hardware Summary Banner
        LinearLayout hwCard = card(getString(R.string.settings_hw_header));
        addInfoRow(hwCard, "Device", hw.deviceName);
        addInfoRow(hwCard, "GPU", hw.gpuRenderer + " (" + hw.gpuTier.label + ")");
        addInfoRow(hwCard, "Memory", hw.ramMb + " MB · " + hw.ramTier.label);
        addInfoRow(hwCard, "CPU Topology", hw.cpuTopologySummary());
        addInfoRow(hwCard, "Shader / PSO Cache", Setup.bytes(DeviceProfile.cacheSizeBytes(this))
                + " · " + DeviceProfile.drawnPipelinesCount(this) + " drawn · "
                + DeviceProfile.warmBadCount(this) + " quarantined");
        content.addView(hwCard);

        // 2. Profile Preset Strip
        LinearLayout presetSection = card(getString(R.string.settings_profiles_header));
        TextView presetHint = new TextView(this);
        presetHint.setText(R.string.settings_profiles_desc);
        presetHint.setTextColor(TEXT_SECONDARY);
        presetHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        presetHint.setPadding(0, 0, 0, dp(10));
        presetSection.addView(presetHint);

        HorizontalScrollView hScroll = new HorizontalScrollView(this);
        hScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        addPresetChip(chips, DeviceProfile.Preset.AUTO, getString(R.string.profile_auto));
        addPresetChip(chips, DeviceProfile.Preset.MALI_8GB_BALANCED, getString(R.string.profile_mali_balanced));
        addPresetChip(chips, DeviceProfile.Preset.MAX_PERF_120HZ, getString(R.string.profile_max_120hz));
        addPresetChip(chips, DeviceProfile.Preset.BATTERY_ULTRALITE, getString(R.string.profile_battery_lite));
        addPresetChip(chips, DeviceProfile.Preset.FLAGSHIP_NATIVE, getString(R.string.profile_flagship));
        addPresetChip(chips, DeviceProfile.Preset.CPU_SAFE, getString(R.string.profile_cpu_safe));
        if (cfg.preset == DeviceProfile.Preset.CUSTOM) {
            addPresetChip(chips, DeviceProfile.Preset.CUSTOM, getString(R.string.profile_custom));
        }
        hScroll.addView(chips);
        presetSection.addView(hScroll);
        content.addView(presetSection);

        // 2.5 Fast-Launch & Caching (Mach-O Patch Sidecar + Offline Metal Shader Baker + Idle PSO Pre-Warm)
        ShaderBaker.Metrics flMetrics = ShaderBaker.snapshot(this);
        LinearLayout fastCard = card(getString(R.string.settings_fast_launch_header));
        flPatchValue = addInfoRowValue(fastCard, "Mach-O Patch Cache", "");
        flBakedValue = addInfoRowValue(fastCard, "Baked Shaders", "");
        flPsoValue = addInfoRowValue(fastCard, "Pre-Warmed PSOs", "");
        flStatusValue = addInfoRowValue(fastCard, "Baker State", "");

        addSwitchRow(fastCard, getString(R.string.setting_fast_launch),
                getString(R.string.setting_fast_launch_desc), cfg.fastLaunchEnabled, checked -> {
                    cfg.fastLaunchEnabled = checked;
                    DeviceProfile.save(this, cfg);
                    rebuildContent();
                });

        addSwitchRow(fastCard, getString(R.string.setting_patch_cache),
                getString(R.string.setting_patch_cache_desc), cfg.patchOffsetCache, checked -> {
                    cfg.patchOffsetCache = checked;
                    DeviceProfile.save(this, cfg);
                    rebuildContent();
                });

        addSwitchRow(fastCard, getString(R.string.setting_auto_bake),
                getString(R.string.setting_auto_bake_desc), cfg.autoBakeShaders, checked -> {
                    cfg.autoBakeShaders = checked;
                    DeviceProfile.save(this, cfg);
                    rebuildContent();
                });

        addSwitchRow(fastCard, getString(R.string.setting_idle_pso_prewarm),
                getString(R.string.setting_idle_pso_prewarm_desc), cfg.idlePsoPrewarm, checked -> {
                    cfg.idlePsoPrewarm = checked;
                    DeviceProfile.save(this, cfg);
                    rebuildContent();
                });

        flBakeBtn = pillButton(getString(R.string.setting_bake_now), true, v -> {
            if (ShaderBaker.isRunning()) {
                manualBakePendingToast = false;
                ShaderBaker.cancel();
                Toast.makeText(this, R.string.setting_bake_cancelled, Toast.LENGTH_SHORT).show();
            } else {
                manualBakePendingToast = true;
                if (ShaderBaker.startManualBake(this)) {
                    Toast.makeText(this, R.string.setting_bake_started, Toast.LENGTH_SHORT).show();
                }
            }
            updateFastLaunchViews(ShaderBaker.snapshot(this));
        });
        flBakeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams bakeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        bakeLp.topMargin = dp(8);
        fastCard.addView(flBakeBtn, bakeLp);

        flClearBtn = pillButton(
                getString(R.string.setting_clear_launch_caches, Setup.bytes(flMetrics.patchCacheBytes)),
                false, v -> {
                    manualBakePendingToast = false;
                    long freed = ShaderBaker.clearAll(this);
                    Toast.makeText(this,
                            getString(R.string.setting_launch_caches_cleared, Setup.bytes(freed)),
                            Toast.LENGTH_SHORT).show();
                    updateFastLaunchViews(ShaderBaker.snapshot(this));
                });
        LinearLayout.LayoutParams flClrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        flClrLp.topMargin = dp(8);
        fastCard.addView(flClearBtn, flClrLp);
        updateFastLaunchViews(flMetrics);
        content.addView(fastCard);

        // 3. Graphics, Liquid Glass & Shader Replacement
        LinearLayout gpuCard = card(getString(R.string.settings_gpu_header));
        addSegmentedRow(gpuCard, getString(R.string.setting_gpu_mode),
                new String[] {"Auto", "Force Vulkan", "CPU Safe"},
                new String[] {DeviceProfile.GPU_AUTO, DeviceProfile.GPU_VULKAN, DeviceProfile.GPU_CPU},
                cfg.gpuMode, val -> { cfg.gpuMode = val; markCustom(); });

        addSegmentedRow(gpuCard, getString(R.string.setting_glass_scale),
                new String[] {"0.25x", "0.375x", "0.5x", "0.75x", "1.0x"},
                new String[] {"0.25", "0.375", "0.5", "0.75", "1.0"},
                formatScale(cfg.glassScale), val -> {
                    cfg.glassScale = Float.parseFloat(val);
                    markCustom();
                });

        addSwitchRow(gpuCard, getString(R.string.setting_glass_adaptive),
                getString(R.string.setting_glass_adaptive_desc), cfg.glassAdaptive, checked -> {
                    cfg.glassAdaptive = checked;
                    markCustom();
                });

        addSegmentedRow(gpuCard, getString(R.string.setting_attachment_mode),
                new String[] {"Auto", "Copy", "Feedback", "Subpass"},
                new String[] {DeviceProfile.ATTACH_AUTO, DeviceProfile.ATTACH_COPY,
                        DeviceProfile.ATTACH_FEEDBACK, DeviceProfile.ATTACH_SUBPASS},
                cfg.attachmentMode, val -> { cfg.attachmentMode = val; markCustom(); });

        addSegmentedRow(gpuCard, getString(R.string.setting_surface_ram),
                new String[] {"256 MiB", "512 MiB", "1024 MiB"},
                new String[] {"256", "512", "1024"},
                String.valueOf(cfg.surfaceRamMib), val -> {
                    cfg.surfaceRamMib = Integer.parseInt(val);
                    markCustom();
                });

        addSwitchRow(gpuCard, getString(R.string.setting_shader_replace),
                getString(R.string.setting_shader_replace_desc), cfg.shaderReplace, checked -> {
                    cfg.shaderReplace = checked;
                    markCustom();
                });

        addSwitchRow(gpuCard, getString(R.string.setting_turnip_loader),
                getString(R.string.setting_turnip_loader_desc), cfg.turnipLoader, checked -> {
                    cfg.turnipLoader = checked;
                    markCustom();
                });

        // Custom Vulkan Driver Manager (Turnip / experimental PanVK via SAF + canary rollback)
        TextView drvTitle = new TextView(this);
        drvTitle.setText(R.string.setting_custom_driver_header);
        drvTitle.setTextColor(TEXT_PRIMARY);
        drvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        drvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        drvTitle.setPadding(0, dp(10), 0, dp(6));
        gpuCard.addView(drvTitle);

        DriverManager.RollbackEvent rb = DriverManager.lastRollbackEvent(this);
        if (rb.rolledBack) {
            TextView rbBanner = new TextView(this);
            rbBanner.setText(getString(R.string.setting_driver_rollback_banner, rb.driverName));
            rbBanner.setTextColor(AMBER);
            rbBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            rbBanner.setPadding(dp(10), dp(8), dp(10), dp(8));
            GradientDrawable rbBg = new GradientDrawable();
            rbBg.setColor(0xFF241C10);
            rbBg.setCornerRadius(dp(10));
            rbBg.setStroke(dp(1), AMBER);
            rbBanner.setBackground(rbBg);
            LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rbLp.bottomMargin = dp(8);
            gpuCard.addView(rbBanner, rbLp);
        }

        List<DriverManager.DriverRecord> drivers = DriverManager.listDrivers(this);
        HorizontalScrollView drvScroll = new HorizontalScrollView(this);
        drvScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout drvRow = new LinearLayout(this);
        drvRow.setOrientation(LinearLayout.HORIZONTAL);
        boolean stockSelected = DriverManager.STOCK_ID.equals(cfg.activeDriverId)
                || DriverManager.findDriver(this, cfg.activeDriverId) == null;
        Button stockChip = pillButton(getString(R.string.setting_custom_driver_stock), stockSelected, v -> {
            cfg.activeDriverId = DriverManager.STOCK_ID;
            DriverManager.clearRollbackNotice(this);
            DeviceProfile.save(this, cfg);
            rebuildContent();
        });
        LinearLayout.LayoutParams dChipLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(42));
        dChipLp.rightMargin = dp(6);
        drvRow.addView(stockChip, dChipLp);

        for (final DriverManager.DriverRecord drv : drivers) {
            boolean sel = drv.id.equals(cfg.activeDriverId);
            String label = drv.displayLabel();
            if (DriverManager.STATUS_VERIFIED.equals(drv.status)) label += " ✓";
            else if (DriverManager.STATUS_ROLLED_BACK.equals(drv.status)) label += " !";
            Button chip = pillButton(label, sel, v -> {
                cfg.activeDriverId = drv.id;
                DriverManager.clearRollbackNotice(this);
                DeviceProfile.save(this, cfg);
                rebuildContent();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(42));
            lp.rightMargin = dp(6);
            drvRow.addView(chip, lp);
        }
        drvScroll.addView(drvRow);
        gpuCard.addView(drvScroll);

        Button importDriverBtn = pillButton(getString(R.string.setting_import_driver), false, v ->
                launchDocumentPicker(REQ_IMPORT_DRIVER, new String[] {"application/zip", "application/octet-stream", "*/*"}));
        LinearLayout.LayoutParams impDrvLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        impDrvLp.topMargin = dp(8);
        gpuCard.addView(importDriverBtn, impDrvLp);

        if (!stockSelected) {
            final String activeId = cfg.activeDriverId;
            Button removeDriverBtn = pillButton(getString(R.string.setting_remove_driver), false, v -> {
                if (DriverManager.deleteDriver(this, activeId)) {
                    cfg.activeDriverId = DriverManager.STOCK_ID;
                    Toast.makeText(this, R.string.setting_driver_removed, Toast.LENGTH_SHORT).show();
                    rebuildContent();
                }
            });
            LinearLayout.LayoutParams rmDrvLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
            rmDrvLp.topMargin = dp(8);
            gpuCard.addView(removeDriverBtn, rmDrvLp);
        }

        // Bundled Core SPIR-V Shader Pack + SAF Pack Importer
        ShaderPackManager.PackSummary pack = ShaderPackManager.summary(this);
        TextView packInfo = new TextView(this);
        packInfo.setText(getString(R.string.setting_shader_pack_summary,
                pack.packVersion, pack.totalActiveCount, pack.importedCount));
        packInfo.setTextColor(TEXT_SECONDARY);
        packInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        packInfo.setPadding(0, dp(10), 0, dp(4));
        gpuCard.addView(packInfo);

        Button importPackBtn = pillButton(getString(R.string.setting_import_shader_pack), false, v ->
                launchDocumentPicker(REQ_IMPORT_SHADER_PACK, new String[] {"application/zip", "application/octet-stream", "*/*"}));
        LinearLayout.LayoutParams impPackLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        impPackLp.topMargin = dp(4);
        gpuCard.addView(importPackBtn, impPackLp);

        Button resetPackBtn = pillButton(getString(R.string.setting_reset_shader_pack), false, v -> {
            int restored = ShaderPackManager.resetToBundledCore(this);
            Toast.makeText(this, getString(R.string.setting_shader_pack_reset, restored),
                    Toast.LENGTH_SHORT).show();
            rebuildContent();
        });
        LinearLayout.LayoutParams rstPackLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        rstPackLp.topMargin = dp(8);
        gpuCard.addView(resetPackBtn, rstPackLp);

        Button clearCacheBtn = pillButton(
                getString(R.string.setting_clear_cache, Setup.bytes(DeviceProfile.cacheSizeBytes(this))),
                false, v -> {
                    long freed = DeviceProfile.clearShaderCache(this);
                    Toast.makeText(this, getString(R.string.setting_cache_cleared, Setup.bytes(freed)),
                            Toast.LENGTH_SHORT).show();
                    rebuildContent();
                });
        LinearLayout.LayoutParams clrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        clrLp.topMargin = dp(8);
        gpuCard.addView(clearCacheBtn, clrLp);

        int badCount = DeviceProfile.warmBadCount(this);
        Button clearQuarantineBtn = pillButton(
                getString(R.string.setting_reset_quarantine, badCount),
                false, v -> {
                    int cleared = DeviceProfile.clearQuarantine(this);
                    Toast.makeText(this, getString(R.string.setting_quarantine_cleared, cleared),
                            Toast.LENGTH_SHORT).show();
                    rebuildContent();
                });
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        qLp.topMargin = dp(8);
        gpuCard.addView(clearQuarantineBtn, qLp);
        content.addView(gpuCard);

        // 4. Display, VSync & Native Android APIs
        LinearLayout dispCard = card(getString(R.string.settings_display_header));
        addSegmentedRow(dispCard, getString(R.string.setting_refresh_cap),
                new String[] {"Auto", "60 Hz", "90 Hz", "120 Hz"},
                new String[] {"0", "60", "90", "120"},
                String.valueOf(cfg.refreshCapHz), val -> {
                    cfg.refreshCapHz = Integer.parseInt(val);
                    markCustom();
                });

        addSwitchRow(dispCard, getString(R.string.setting_vsync),
                getString(R.string.setting_vsync_desc), cfg.vsyncEnabled, checked -> {
                    cfg.vsyncEnabled = checked;
                    markCustom();
                });

        addSwitchRow(dispCard, getString(R.string.setting_adpf),
                getString(R.string.setting_adpf_desc), cfg.adpfEnabled, checked -> {
                    cfg.adpfEnabled = checked;
                    markCustom();
                });

        addSwitchRow(dispCard, getString(R.string.setting_afbc),
                getString(R.string.setting_afbc_desc), cfg.afbcEnabled, checked -> {
                    cfg.afbcEnabled = checked;
                    markCustom();
                });

        addSwitchRow(dispCard, getString(R.string.setting_hw_video),
                getString(R.string.setting_hw_video_desc), cfg.hwVideoDecode, checked -> {
                    cfg.hwVideoDecode = checked;
                    markCustom();
                });

        addSwitchRow(dispCard, getString(R.string.setting_native_aaudio),
                getString(R.string.setting_native_aaudio_desc), cfg.nativeAaudio, checked -> {
                    cfg.nativeAaudio = checked;
                    markCustom();
                });

        addSegmentedRow(dispCard, getString(R.string.setting_thermal_policy),
                new String[] {"Balanced", "Aggressive", "Off"},
                new String[] {DeviceProfile.THERMAL_BALANCED, DeviceProfile.THERMAL_AGGRESSIVE, DeviceProfile.THERMAL_OFF},
                cfg.thermalPolicy, val -> { cfg.thermalPolicy = val; markCustom(); });
        content.addView(dispCard);

        // 5. CPU, Memory, Caching & Boot UI
        LinearLayout sysCard = card(getString(R.string.settings_system_header));
        addSwitchRow(sysCard, getString(R.string.setting_low_ram),
                getString(R.string.setting_low_ram_desc), cfg.lowRamMode, checked -> {
                    cfg.lowRamMode = checked;
                    markCustom();
                });

        addSwitchRow(sysCard, getString(R.string.setting_minimal_services),
                getString(R.string.setting_minimal_services_desc), cfg.minimalServices, checked -> {
                    cfg.minimalServices = checked;
                    markCustom();
                });

        addSwitchRow(sysCard, getString(R.string.setting_affinity),
                getString(R.string.setting_affinity_desc), cfg.affinityAuto, checked -> {
                    cfg.affinityAuto = checked;
                    markCustom();
                });

        addSwitchRow(sysCard, getString(R.string.setting_stat_cache),
                getString(R.string.setting_stat_cache_desc), cfg.statCacheEnabled, checked -> {
                    cfg.statCacheEnabled = checked;
                    markCustom();
                });

        addSwitchRow(sysCard, getString(R.string.setting_boot_icon),
                getString(R.string.setting_boot_icon_desc), cfg.bootSettingsIcon, checked -> {
                    cfg.bootSettingsIcon = checked;
                    DeviceProfile.save(this, cfg);
                });

        addSwitchRow(sysCard, getString(R.string.setting_pinned_pill),
                getString(R.string.setting_pinned_pill_desc), cfg.pinnedCornerPill, checked -> {
                    cfg.pinnedCornerPill = checked;
                    DeviceProfile.save(this, cfg);
                });
        content.addView(sysCard);

        // 6. Diagnostics, Calibration & Switchable Logs
        LinearLayout diagCard = card(getString(R.string.settings_diag_header));
        addSegmentedRow(diagCard, getString(R.string.setting_log_viewer, activeLogFile),
                new String[] {"gpu-host", "gpu-probe", "ikernel", "profile.json", "calibration"},
                new String[] {"gpu-host.log", "gpu-probe.log", "ikernel.log", "device-profile.json", "calibration-override.json"},
                activeLogFile, val -> {
                    activeLogFile = val;
                    if (logView != null) logView.setText(readLogTail(activeLogFile));
                });

        logView = new TextView(this);
        logView.setText(readLogTail(activeLogFile));
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logView.setTextColor(TEXT_SECONDARY);
        logView.setTextIsSelectable(true);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(0xFF0A0C0B);
        logBg.setCornerRadius(dp(10));
        logView.setBackground(logBg);
        logView.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        logLp.topMargin = dp(6);
        diagCard.addView(logView, logLp);

        Button importCalBtn = pillButton(getString(R.string.setting_import_calibration), false, v ->
                launchDocumentPicker(REQ_IMPORT_CALIBRATION, new String[] {"application/json", "text/plain", "*/*"}));
        LinearLayout.LayoutParams calLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        calLp.topMargin = dp(10);
        diagCard.addView(importCalBtn, calLp);

        Button copyDiag = pillButton(getString(R.string.settings_copy_diag), false, v -> {
            String report = DeviceProfile.diagnosticReport(this);
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("iDroid Diagnostics", report));
                Toast.makeText(this, R.string.phantom_copied, Toast.LENGTH_SHORT).show();
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        copyLp.topMargin = dp(10);
        diagCard.addView(copyDiag, copyLp);
        content.addView(diagCard);
    }

    private void launchDocumentPicker(int requestCode, String[] mimeTypes) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        if (mimeTypes != null && mimeTypes.length > 0) {
            i.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
        }
        startActivityForResult(i, requestCode);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final Uri uri = data.getData();
        if (requestCode == REQ_IMPORT_DRIVER) {
            new Thread(() -> {
                try {
                    DriverManager.DriverRecord rec = DriverManager.importDriverZip(this, uri);
                    cfg.activeDriverId = rec.id;
                    DriverManager.clearRollbackNotice(this);
                    DeviceProfile.save(this, cfg);
                    runOnUiThread(() -> {
                        Toast.makeText(this, getString(R.string.setting_driver_imported, rec.displayLabel()),
                                Toast.LENGTH_LONG).show();
                        rebuildContent();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "Driver import failed: " + e.getMessage(),
                            Toast.LENGTH_LONG).show());
                }
            }, "import-driver").start();
        } else if (requestCode == REQ_IMPORT_SHADER_PACK) {
            new Thread(() -> {
                try {
                    ShaderPackManager.ImportResult res = ShaderPackManager.importShaderPack(this, uri);
                    runOnUiThread(() -> {
                        Toast.makeText(this, res.detail, Toast.LENGTH_LONG).show();
                        rebuildContent();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "Shader import failed: " + e.getMessage(),
                            Toast.LENGTH_LONG).show());
                }
            }, "import-shaders").start();
        } else if (requestCode == REQ_IMPORT_CALIBRATION) {
            new Thread(() -> {
                try {
                    String json = readUriText(uri);
                    String applied = DeviceProfile.applyCalibrationJson(this, json);
                    cfg = DeviceProfile.load(this);
                    runOnUiThread(() -> {
                        applyLiveNativeTuning();
                        Toast.makeText(this, getString(R.string.setting_calibration_applied, applied),
                                Toast.LENGTH_LONG).show();
                        rebuildContent();
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "Calibration import failed: " + e.getMessage(),
                            Toast.LENGTH_LONG).show());
                }
            }, "import-calibration").start();
        }
    }

    private String readUriText(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new java.io.IOException("Unable to open file");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            for (int n; (n = in.read(buf)) > 0; ) {
                total += n;
                if (total > 256 * 1024) throw new java.io.IOException("Calibration file too large");
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private void markCustom() {
        cfg.preset = DeviceProfile.Preset.CUSTOM;
        DeviceProfile.save(this, cfg);
        applyLiveNativeTuning();
        rebuildContent();
    }

    private void applyLiveNativeTuning() {
        int glassPermille = Math.round(cfg.glassScale * 1000f);
        boolean adaptive = cfg.glassAdaptive && !DeviceProfile.THERMAL_OFF.equals(cfg.thermalPolicy);
        DisplayLink.configureTuning(cfg.adpfEnabled, cfg.vsyncEnabled, glassPermille, adaptive);
    }

    private void applyAndRestart() {
        DeviceProfile.save(this, cfg);
        applyLiveNativeTuning();
        Toast.makeText(this, R.string.settings_restarting, Toast.LENGTH_SHORT).show();
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            Kernel.shutdown();
            runOnUiThread(() -> {
                Intent i = new Intent(this, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                finish();
            });
        }, "restart-ios").start();
    }

    private void addPresetChip(LinearLayout parent, DeviceProfile.Preset preset, String label) {
        boolean active = cfg.preset == preset;
        Button b = pillButton(label, active, v -> {
            if (preset == DeviceProfile.Preset.CUSTOM) return;
            boolean keepBoot = cfg.bootSettingsIcon;
            boolean keepPinned = cfg.pinnedCornerPill;
            cfg = DeviceProfile.forPreset(preset, hw);
            cfg.bootSettingsIcon = keepBoot;
            cfg.pinnedCornerPill = keepPinned;
            DeviceProfile.save(this, cfg);
            applyLiveNativeTuning();
            rebuildContent();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(44));
        lp.rightMargin = dp(8);
        parent.addView(b, lp);
    }

    private LinearLayout card(String header) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(16));
        bg.setStroke(dp(1), CARD_STROKE);
        c.setBackground(bg);
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        c.setLayoutParams(lp);

        TextView h = new TextView(this);
        h.setText(header);
        h.setTextColor(EMERALD);
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setPadding(0, 0, 0, dp(10));
        c.addView(h);
        return c;
    }

    private void addInfoRow(LinearLayout parent, String label, String value) {
        addInfoRowValue(parent, label, value);
    }

    private TextView addInfoRowValue(LinearLayout parent, String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(3), 0, dp(3));
        TextView k = new TextView(this);
        k.setText(label);
        k.setTextColor(TEXT_SECONDARY);
        k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        row.addView(k, new LinearLayout.LayoutParams(dp(130), LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(TEXT_PRIMARY);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(v, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(row);
        return v;
    }

    private void updateFastLaunchViews(ShaderBaker.Metrics m) {
        if (flPatchValue == null || m == null) return;
        flPatchValue.setText(m.patchCacheEntries + " sidecars · " + Setup.bytes(m.patchCacheBytes));
        flBakedValue.setText(m.bakedShaderCount + " .metallib archives");
        flPsoValue.setText(m.warmedPsoCount + " pipelines");
        flStatusValue.setText(m.statusLabel());
        if (m.state == ShaderBaker.State.PAUSED_THERMAL) {
            flStatusValue.setTextColor(AMBER);
        } else if (m.state == ShaderBaker.State.READY) {
            flStatusValue.setTextColor(EMERALD);
        } else {
            flStatusValue.setTextColor(TEXT_PRIMARY);
        }
        if (flBakeBtn != null) {
            flBakeBtn.setText(m.running
                    ? getString(R.string.setting_bake_cancel, m.statusLabel())
                    : getString(R.string.setting_bake_now));
        }
        if (flClearBtn != null) {
            flClearBtn.setText(getString(R.string.setting_clear_launch_caches, Setup.bytes(m.patchCacheBytes)));
        }
    }

    private interface StringConsumer {
        void accept(String value);
    }

    private interface BoolConsumer {
        void accept(boolean value);
    }

    private void addSegmentedRow(LinearLayout parent, String label, String[] labels, String[] values,
                                 String current, StringConsumer onChange) {
        TextView title = new TextView(this);
        title.setText(label);
        title.setTextColor(TEXT_PRIMARY);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, dp(8), 0, dp(6));
        parent.addView(title);

        HorizontalScrollView hs = new HorizontalScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < labels.length; i++) {
            final String val = values[i];
            boolean selected = val.equals(current);
            Button b = pillButton(labels[i], selected, v -> {
                if (!val.equals(current)) onChange.accept(val);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(42));
            lp.rightMargin = dp(6);
            row.addView(b, lp);
        }
        hs.addView(row);
        parent.addView(hs);
    }

    private void addSwitchRow(LinearLayout parent, String label, String subtitle,
                              boolean checked, BoolConsumer onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(0, dp(8), 0, dp(8));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(TEXT_PRIMARY);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        texts.addView(t);

        TextView sub = new TextView(this);
        sub.setText(subtitle);
        sub.setTextColor(TEXT_SECONDARY);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setMinWidth(dp(48));
        sw.setMinHeight(dp(48));
        sw.setContentDescription(label);
        sw.setThumbTintList(ColorStateList.valueOf(checked ? EMERALD : 0xFFB5BCB7));
        sw.setTrackTintList(ColorStateList.valueOf(checked ? 0x553DDC84 : 0xFF343B37));
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> onChange.accept(isChecked));
        row.addView(sw);
        parent.addView(row);
    }

    private Button pillButton(String text, boolean active, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTextColor(active ? Color.BLACK : TEXT_PRIMARY);
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setMinHeight(dp(42));
        b.setMinimumHeight(dp(42));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(active ? EMERALD : PILL_OFF);
        bg.setCornerRadius(dp(22));
        if (!active) bg.setStroke(dp(1), CARD_STROKE);
        b.setBackground(bg);
        b.setOnClickListener(click);
        return b;
    }

    private String formatScale(float s) {
        if (Math.abs(s - 0.25f) < 0.02f) return "0.25";
        if (Math.abs(s - 0.375f) < 0.02f) return "0.375";
        if (Math.abs(s - 0.5f) < 0.02f) return "0.5";
        if (Math.abs(s - 0.75f) < 0.02f) return "0.75";
        return "1.0";
    }

    private String readLogTail(String fileName) {
        if ("device-profile.json".equals(fileName)) {
            String summary = DeviceProfile.readDeviceProfileSummary(this);
            return summary.isEmpty() ? getString(R.string.setting_log_empty, "gpu/cache/device-profile.json") : summary;
        }
        if ("calibration-override.json".equals(fileName)) {
            String cal = DeviceProfile.readCalibrationSummary(this);
            return cal.isEmpty() ? getString(R.string.setting_log_empty, "gpu/cache/calibration-override.json") : cal;
        }
        File f = new File(Kernel.home(this), fileName);
        if (!f.exists() || f.length() == 0) {
            return getString(R.string.setting_log_empty, fileName);
        }
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            int readLen = (int) Math.min(len, 6144);
            raf.seek(len - readLen);
            byte[] buf = new byte[readLen];
            raf.readFully(buf);
            return new String(buf, StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return String.format(Locale.US, "Cannot read %s: %s", fileName, e.getMessage());
        }
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
}
