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

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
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

    private DeviceProfile.HardwareInfo hw;
    private DeviceProfile.Config cfg;
    private LinearLayout content;
    private TextView logView;
    private String activeLogFile = "gpu-host.log";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);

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
        rebuildContent();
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

        // 6. Diagnostics & Switchable Logs
        LinearLayout diagCard = card(getString(R.string.settings_diag_header));
        addSegmentedRow(diagCard, getString(R.string.setting_log_viewer, activeLogFile),
                new String[] {"gpu-host", "gpu-probe", "ikernel", "profile.json"},
                new String[] {"gpu-host.log", "gpu-probe.log", "ikernel.log", "device-profile.json"},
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
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(3), 0, dp(3));
        TextView k = new TextView(this);
        k.setText(label);
        k.setTextColor(TEXT_SECONDARY);
        k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        row.addView(k, new LinearLayout.LayoutParams(dp(120), LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(TEXT_PRIMARY);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(v, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(row);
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
            return summary.isEmpty() ? getString(R.string.settings_log_empty, "gpu/cache/device-profile.json") : summary;
        }
        File f = new File(Kernel.home(this), fileName);
        if (!f.exists() || f.length() == 0) {
            return getString(R.string.settings_log_empty, fileName);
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
