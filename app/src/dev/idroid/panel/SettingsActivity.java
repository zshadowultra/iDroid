// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import java.util.Locale;
import java.nio.charset.StandardCharsets;
import java.io.RandomAccessFile;
import java.io.File;
import android.widget.Toast;
import android.widget.Switch;
import android.widget.HorizontalScrollView;
import android.widget.Button;
import android.content.res.ColorStateList;
import android.content.Intent;
import android.content.ClipboardManager;
import android.content.ClipData;
import android.graphics.Color;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import android.net.Uri;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * The app's settings: what the launcher's shortcut opens (a long press on the app's icon,
 * res/xml/shortcuts.xml). Checking for a new version (UpdateCheck), reporting a problem on
 * GitHub, about the app, and the licenses. A task of its
 * own (AndroidManifest.xml), so that opening it leaves iOS's where it is.
 */
public final class SettingsActivity extends Activity {
    private enum Page { MAIN, ABOUT, LICENSES, TEXT, PROFILES }

    private static final int REQ_IMPORT_DRIVER = 301;
    private static final int REQ_IMPORT_SHADER_PACK = 302;
    private static final int REQ_IMPORT_CALIBRATION = 303;
    private static final int EMERALD = 0xFF3DDC84;

    private static final int CARD = 0xFF1C1C1E, LINE = 0xFF38383A;
    private static final int TEXT_PRIMARY = 0xFFF5F5F7, TEXT_SECONDARY = 0xFF9EA6A0;
    private Ui ui;
    private int WHITE, GREY, GREEN, RED;  // the palette (Ui), under the names the code reads
    static final String SITE = "https://idroid.run";
    static final String SOURCE = "https://github.com/" + UpdateCheck.REPO;

    private Page page = Page.MAIN;
    private String textAsset;  // the TEXT page's: an asset of the APK (the licenses)
    private String hint;       // a choice just made, said under the card it belongs to
    private TextView back, title;
    private LinearLayout body;
    private ScrollView scroll;
    private TextView updateDetail, logsDetail;
    private final BootDiagnostics diagnostics = new BootDiagnostics();
    private AlertDialog crashes;

    @Override protected void onStart() {
        super.onStart();
        diagnostics.resume();
    }

    @Override protected void onStop() {
        diagnostics.pause();
        if (crashes != null) crashes.dismiss();
        super.onStop();
    }
    private boolean checking, collecting;

    // Performance profiles (the fork's Settings & Profiles UI, as the PROFILES page).
    private static final int PCARD = 0xFF141715, PCARD_STROKE = 0xFF252A27,
            PILL_OFF = 0xFF1F2421, AMBER = 0xFFFFB340;
    private DeviceProfile.HardwareInfo hw;
    private DeviceProfile.Config cfg;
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
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        DriverManager.checkAndRollbackIfCrashed(this);
        ShaderPackManager.ensureCorePackInstalled(this);
        hw = DeviceProfile.probeHardware(this);
        cfg = DeviceProfile.load(this);
        WindowBrightness.apply(this);
        ui = new Ui(this);
        WHITE = ui.textPrimary;
        GREY = ui.textSecondary;
        GREEN = ui.ok;
        RED = ui.error;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(12), dp(16), dp(4));
        back = new TextView(this);
        back.setText("‹");
        back.setTextSize(34);
        back.setTextColor(GREEN);
        back.setPadding(dp(8), 0, dp(12), dp(4));
        back.setContentDescription(getString(R.string.back));
        back.setOnClickListener(v -> goBack());
        bar.addView(back);
        title = new TextView(this);
        title.setTextSize(28);
        title.setTextColor(WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(title);
        root.addView(bar);

        scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(8), dp(16), dp(24));
        scroll.addView(body);
        ui.column(body);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
        ShaderBaker.addListener(bakerListener);

        if (saved != null) {
            page = Page.valueOf(saved.getString("page", Page.MAIN.name()));
            textAsset = saved.getString("text");
        }
        if (Build.VERSION.SDK_INT >= 33) takeBack();
        render();
    }

    @Override
    protected void onDestroy() {
        ShaderBaker.removeListener(bakerListener);
        super.onDestroy();
    }

    /** Refresh the current page (the Neon lane's rebuildContent, now page-based). */
    private void rebuildContent() {
        render();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("page", page.name());
        out.putString("text", textAsset);
    }

    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {  // before Android 13
        goBack();
    }

    private void goBack() {
        switch (page) {
            case MAIN: finish(); return;
            case TEXT: go(Page.LICENSES, false); return;
            default: go(Page.MAIN, false);
        }
    }

    private void go(Page p) {
        go(p, true);
    }

    private void go(Page p, boolean forward) {
        page = p;
        hint = null;  // a choice's note belongs to the page it was made on
        render();
        scroll.scrollTo(0, 0);
        SpringMotion.animatePageTransition(body, forward);
    }

    private void render() {
        body.removeAllViews();
        updateDetail = logsDetail = null;
        switch (page) {
            case MAIN: main(); break;
            case ABOUT: about(); break;
            case LICENSES: licenses(); break;
            case TEXT: text(); break;
            case PROFILES: profiles(); break;
        }
    }

    // ---- the pages ----

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == MicLink.REQUEST) {
            MicLink.toggle(this, results.length > 0 && results[0] == 0);
            render();
        }
    }

    private void main() {
        title.setText(R.string.settings_title);
        LinearLayout g = group(null);
        updateDetail = row(g, getString(R.string.settings_update), getString(R.string.settings_version, version()), v -> checkUpdate());
        if (checking) updateDetail.setText(R.string.update_checking);
        g = group(getString(R.string.settings_device));
        Device current = Device.current(this);
        for (Device d : Device.listed()) {
            boolean now = d == current;
            String detail = d.system + " " + d.version + (now ? " · " + getString(R.string.settings_device_current) : "");
            row(g, d.name, detail, v -> { if (!now) switchTo(d); });
        }
        if (current.ios()) {
            row(g, getString(R.string.ipa_pick), getString(R.string.ipa_pick_detail, current.system),
                    v -> InstallActivity.pick(this));
            row(g, getString(R.string.ipa_history), getString(R.string.ipa_history_detail),
                    v -> { Installer.recover(this); InstallHistory.show(this); });
            row(g, getString(R.string.net_check), getString(R.string.net_check_detail),
                    v -> NetworkCheck.show(this, current));
        }
        if (current == Device.PHONE && MainActivity.hasPip(this)) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            boolean on = prefs.getBoolean(MainActivity.PIP, false);
            ui.switchRow(g, getString(R.string.settings_pip),
                    getString(on ? R.string.settings_pip_on : R.string.settings_pip_off, current.words(current.kind)), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.PIP, checked).apply();
                        button.post(this::render);  // (not inside the switch's own callback)
                    });
        }
        if (current == Device.PHONE && android.os.Build.VERSION.SDK_INT >= 30) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            boolean on = prefs.getBoolean(MainActivity.NAV_BAR, false);
            ui.switchRow(g, getString(R.string.settings_nav_bar),
                    getString(on ? R.string.settings_nav_bar_on : R.string.settings_nav_bar_off), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.NAV_BAR, checked).apply();
                        button.post(this::render);
                    });
        }
        if (current == Device.WATCH) {
            // On a wrist by default: a watch on its charger shows Nightstand mode when left alone.
            boolean on = BatteryLink.watchOnCharger(this);
            ui.switchRow(g, getString(R.string.settings_watch_charger),
                    getString(on ? R.string.settings_watch_charger_on : R.string.settings_watch_charger_off), on,
                    (button, checked) -> {
                        BatteryLink.setWatchOnCharger(this, checked);
                        button.post(this::render);
                    });
        }
        if (Device.current(this) == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences(PhoneDisplay.PREFS, MODE_PRIVATE);
            PhoneDisplay display = new PhoneDisplay(prefs.getInt(PhoneDisplay.WIDTH, 390),
                    prefs.getInt(PhoneDisplay.SCALE, 3));
            LinearLayout screen = group(getString(R.string.phone_display));
            row(screen, getString(R.string.phone_zoom), getString(R.string.phone_points, display.points),
                    v -> chooseDisplay(prefs, display, true));
            row(screen, getString(R.string.phone_quality), qualityLabel(display),
                    v -> chooseDisplay(prefs, display, false));
            // The default is worth knowing only while these still are; a choice just made says what it takes.
            ui.footer(screen, hint != null ? hint : getString(R.string.display_next_boot));
        }
        g = group(getString(R.string.panel_brightness));
        android.widget.SeekBar brightness = new android.widget.SeekBar(this);
        android.widget.Switch follow = WindowBrightness.controls(this, null, brightness);
        follow.setText(null);
        ui.controlRow(g, getString(R.string.panel_brightness_follow), null, follow, null);
        LinearLayout.LayoutParams bar = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        bar.leftMargin = bar.rightMargin = dp(16);
        bar.bottomMargin = dp(12);
        g.addView(brightness, bar);

        // Top-level Display Refresh Rate card (60 / 90 / 120 / Adaptive ProMotion)
        cfg = DeviceProfile.load(this);
        LinearLayout refreshCard = heroCard(getString(R.string.setting_refresh_cap));
        TextView refreshDesc = new TextView(this);
        refreshDesc.setText(cfg.refreshCapHz == 0
                ? getString(R.string.setting_refresh_desc_adaptive)
                : getString(R.string.setting_refresh_desc_fixed, cfg.refreshCapHz));
        refreshDesc.setTextColor(GREY);
        refreshDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        refreshDesc.setPadding(0, 0, 0, dp(10));
        refreshCard.addView(refreshDesc);
        addSegmentedRow(refreshCard, null,
                new String[] {getString(R.string.setting_refresh_adaptive), "60 Hz", "90 Hz", "120 Hz"},
                new String[] {"0", "60", "90", "120"},
                String.valueOf(cfg.refreshCapHz), val -> {
                    cfg.refreshCapHz = Integer.parseInt(val);
                    DeviceProfile.save(this, cfg);
                    applyLiveNativeTuning();
                    render();
                });
        body.addView(refreshCard);

        g = group(null);
        row(g, getString(R.string.settings_profiles_header),
                cfg.preset.name() + " · " + (cfg.refreshCapHz == 0
                        ? getString(R.string.setting_refresh_adaptive)
                        : cfg.refreshCapHz + " Hz"),
                v -> go(Page.PROFILES));
        Gpu.RefreshMode refresh = Gpu.RefreshMode.current(this);
        LinearLayout rate = group(null);
        row(rate, getString(R.string.settings_refresh), getString(refresh.detail), v -> chooseRefreshMode(refresh));
        ui.footer(rate, Device.current(this).words(getString(R.string.display_next_boot)));
        if (Gpu.carriesTurnip(this)) {
            Gpu.TurnipMode mode = Gpu.TurnipMode.current(this);
            LinearLayout gpu = group(null);
            row(gpu, getString(R.string.settings_turnip_mode),
                    getString(R.string.settings_turnip_detail, getString(mode.label)), v -> chooseTurnipMode(mode));
            ui.footer(gpu, Device.current(this).words(getString(R.string.display_next_boot)));
        }
        if (Device.current(this) == Device.PHONE) {
            // The features of the running iOS, apart from how it is shown.
            LinearLayout guest = group(null);
            row(guest, getString(R.string.nav_title), getString(R.string.nav_detail), v -> {
                startActivity(new android.content.Intent(this, MainActivity.class)
                        .setAction(GuestQuickActions.ACTION)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
            });
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            ui.switchRow(guest, getString(R.string.nav_button), getString(R.string.nav_button_detail),
                    prefs.getBoolean(QuickButton.ENABLED, false),
                    (button, checked) -> prefs.edit().putBoolean(QuickButton.ENABLED, checked).apply());
            row(guest, getString(R.string.clip_title), getString(R.string.clip_detail), v -> GuestClipboard.menu(this));
            boolean optedIn = MicLink.optedIn(this);
            ui.switchRow(guest, getString(R.string.mic_input),
                    getString(!optedIn ? R.string.mic_disabled :
                            MicLink.enabled(this) ? R.string.mic_enabled : R.string.mic_revoked), optedIn,
                    (button, checked) -> {
                        MicLink.toggle(this, checked);
                        button.post(this::render);
                    });
        }
        g = group(null);
        row(g, getString(R.string.settings_feedback), getString(R.string.settings_feedback_detail), v -> feedback());
        logsDetail = row(g, getString(R.string.settings_logs), getString(R.string.settings_logs_detail), v -> shareLogs());
        if (collecting) logsDetail.setText(R.string.logs_collecting);
        row(g, getString(R.string.diag_title), null, v -> diagnostics.show(this));
        row(g, getString(R.string.exit_title), getString(R.string.exit_detail), v -> ExitReport.preview(this));
        if (Device.current(this).ios())
            row(g, getString(R.string.crashes_title), getString(R.string.crashes_detail), v -> showCrashes());
        g = group(null);
        row(g, getString(R.string.settings_about), null, v -> go(Page.ABOUT));
        row(g, getString(R.string.settings_licenses), null, v -> go(Page.LICENSES));
    }

    private void chooseRefreshMode(Gpu.RefreshMode current) {
        Gpu.RefreshMode[] modes = Gpu.RefreshMode.values();
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; i++) labels[i] = getString(modes[i].label);
        ui.choose(getString(R.string.settings_refresh), labels, current.ordinal(), which -> {
            modes[which].save(this);
            render();
        });
    }

    private void chooseTurnipMode(Gpu.TurnipMode current) {
        Gpu.TurnipMode[] modes = Gpu.TurnipMode.values();
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; i++) labels[i] = getString(modes[i].label);
        ui.choose(getString(R.string.settings_turnip_mode), labels, current.ordinal(), which -> {
            modes[which].save(this);
            render();
        });
    }

    /**
     * Makes the app the other device: the one that runs is powered off, and the app opens
     * again as the other, at the guide's firmware step if that one has none yet. Not while a
     * firmware is downloaded or installed: that is the current device's.
     */
    private void switchTo(Device d) {
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.settings_device_switch, d.name))
                .setMessage(getString(R.string.settings_device_switch_detail, Device.current(this).name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        Kernel.switchTo(app, d);
                        runOnUiThread(() -> {
                            startActivity(new android.content.Intent(app, MainActivity.class)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                            | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
                            finish();
                        });
                    }, "switch device").start();
                })
                .show();
    }

    /** A backing scale and its pixels; at 2× iOS has no status-bar layout, so the clock is not shown. */
    private String qualityLabel(PhoneDisplay mode) {
        if (mode.quality == PhoneDisplay.AUTO) return getString(R.string.phone_quality_auto);
        String label = mode.scale + "× · " + mode.mode();
        return mode.scale == 2 ? label + " · " + getString(R.string.phone_quality_no_clock) : label;
    }

    private void chooseDisplay(android.content.SharedPreferences prefs, PhoneDisplay current, boolean zoom) {
        int[] choices = zoom ? PhoneDisplay.WIDTHS : new int[]{2, 3, PhoneDisplay.AUTO};
        String[] labels = new String[choices.length];
        int checked = 0;
        for (int i = 0; i < choices.length; i++) {
            int n = choices[i];
            if (n == (zoom ? current.points : current.quality)) checked = i;
            labels[i] = zoom ? getString(R.string.phone_points, n)
                    : qualityLabel(new PhoneDisplay(current.points, n));
        }
        ui.choose(getString(zoom ? R.string.phone_zoom : R.string.phone_quality), labels, checked, which -> {
            prefs.edit().putInt(zoom ? PhoneDisplay.WIDTH : PhoneDisplay.SCALE, choices[which]).apply();
            hint = getString(R.string.phone_next_boot);
            render();
        });
    }

    private void about() {
        title.setText(R.string.settings_about);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setGravity(Gravity.CENTER_HORIZONTAL);
        head.setPadding(0, dp(16), 0, dp(8));
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getApplicationInfo().loadIcon(getPackageManager()));
        head.addView(icon, new LinearLayout.LayoutParams(dp(88), dp(88)));
        TextView name = label(head, "iDroid", 24, WHITE);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setPadding(0, dp(10), 0, 0);
        name.setGravity(Gravity.CENTER_HORIZONTAL);
        label(head, getString(R.string.settings_version, version()), 14, GREY).setGravity(Gravity.CENTER_HORIZONTAL);
        body.addView(head);

        paragraph(getString(R.string.about_body));
        LinearLayout g = group(null);
        row(g, getString(R.string.about_site), "idroid.run", v -> UpdateCheck.open(this, SITE));
        row(g, getString(R.string.about_source), "github.com/" + UpdateCheck.REPO, v -> UpdateCheck.open(this, SOURCE));
        row(g, getString(R.string.about_releases), null, v -> UpdateCheck.open(this, SOURCE + "/releases"));
        paragraph(getString(R.string.about_firmware));
        paragraph(getString(R.string.about_trademark));
    }

    private void licenses() {
        title.setText(R.string.settings_licenses);
        paragraph(getString(R.string.licenses_body));
        LinearLayout g = group(null);
        row(g, getString(R.string.licenses_gpl), "GPL-3.0-or-later", v -> showText("LICENSE"));
        if (hasAsset("NOTICES.txt"))
            row(g, getString(R.string.licenses_notices), null, v -> showText("NOTICES.txt"));

        g = group(getString(R.string.licenses_components));
        row(g, "reims-vgpu", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/reims-vgpu"));
        row(g, "metal2vulkan", "GPL-2.0-or-later OR LGPL-3.0-or-later",
                v -> UpdateCheck.open(this, "https://github.com/steelbrain/metal2vulkan"));
        row(g, "go-apfs", "Apache-2.0", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-apfs"));
        row(g, "lzfse-cgo (LZFSE)", "MIT, BSD-3-Clause", v -> UpdateCheck.open(this, "https://github.com/blacktop/lzfse-cgo"));
        row(g, "go-plist", "BSD", v -> UpdateCheck.open(this, "https://github.com/blacktop/go-plist"));
        row(g, "golang-lru", "MPL-2.0", v -> UpdateCheck.open(this, "https://github.com/hashicorp/golang-lru"));
        row(g, "Go", "BSD-3-Clause", v -> UpdateCheck.open(this, "https://go.dev/LICENSE"));
        row(g, getString(R.string.licenses_robot), "CC BY 3.0",
                v -> UpdateCheck.open(this, "https://developer.android.com/distribute/marketing-tools/brand-guidelines"));
    }

    private void showText(String asset) {
        textAsset = asset;
        go(Page.TEXT);
    }

    private void text() {
        title.setText("LICENSE".equals(textAsset) ? R.string.licenses_gpl : R.string.licenses_notices);
        TextView t = label(body, reflow(readAsset(textAsset)), 13, WHITE);
        t.setTextIsSelectable(true);
    }

    /**
     * A license file's lines, broken for a terminal's 80 columns, made into paragraphs that the
     * screen breaks: a line goes on the one before it unless it is blank, or indented (a
     * paragraph's or a section's start), or the one before is blank or a part's heading
     * ("== name", scripts/build-apk.sh).
     */
    static String reflow(String text) {
        StringBuilder out = new StringBuilder();
        String before = "";
        for (String line : text.replace("\r\n", "\n").split("\n", -1)) {
            boolean joins = !before.trim().isEmpty() && !line.trim().isEmpty() && !line.startsWith(" ")
                    && !line.startsWith("\t") && !line.startsWith("==") && !before.startsWith("==");
            if (joins) out.append(' ').append(line.trim());
            else out.append(out.length() > 0 ? "\n" : "").append(line.trim());
            before = line;
        }
        return out.toString();
    }

    // ---- what the rows do ----

    private void checkUpdate() {
        if (checking) return;
        checking = true;
        if (updateDetail != null) {
            updateDetail.setText(R.string.update_checking);
            updateDetail.setTextColor(GREY);
        }
        UpdateCheck.check(this, (newer, error) -> {
            checking = false;
            if (isFinishing() || isDestroyed()) return;
            if (updateDetail != null) {
                if (error != null) {
                    updateDetail.setText(getString(R.string.update_failed, error));
                    updateDetail.setTextColor(RED);
                } else if (newer == null) {
                    updateDetail.setText(getString(R.string.update_latest, version()));
                    updateDetail.setTextColor(GREEN);
                } else {
                    updateDetail.setText(getString(R.string.update_available, newer.version));
                    updateDetail.setTextColor(GREEN);
                }
            }
            if (newer != null) UpdateCheck.offer(this, newer, false);
        });
    }

    /** Read only when opened. No archive, saved history or share intent. */
    private void showCrashes() {
        Device device = Device.current(this);
        if (!device.ios() || crashes != null) return;
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(R.string.crashes_title)
                .setMessage(R.string.crashes_reading).setPositiveButton(android.R.string.ok, null).show();
        crashes = dialog;
        dialog.setOnDismissListener(d -> crashes = null);
        new Thread(() -> {
            java.util.List<AppCrashes.Entry> entries;
            try {
                entries = AppCrashes.read(new java.io.File(device.home(this), "ikernel.log"));
            } catch (IOException | SecurityException | UnsupportedOperationException e) {
                entries = null;
            }
            final java.util.List<AppCrashes.Entry> found = entries;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !dialog.isShowing()) return;
                if (device != Device.current(this)) { dialog.dismiss(); return; }
                if (found == null) { dialog.setMessage(getString(R.string.crashes_failed)); return; }
                StringBuilder message = new StringBuilder(getString(R.string.crashes_scope,
                        AppCrashes.GROUPS, AppCrashes.LIMIT / 1024));
                if (found.isEmpty()) message.append("\n\n").append(getString(R.string.crashes_empty));
                for (AppCrashes.Entry e : found) {
                    message.append("\n\n").append(getString(e.extension ? R.string.crashes_extension
                            : R.string.crashes_app, e.process, e.signal, e.count));
                }
                dialog.setMessage(message);
            });
        }, "app-crashes").start();
    }

    /** The logs in an archive (LogShare), made on a thread of its own, then the share sheet. */
    private void shareLogs() {
        if (collecting) return;
        collecting = true;
        B1Session.ShareRequest benchmark;
        try { benchmark = B1Session.requestShare(); }
        catch (RuntimeException | LinkageError ignored) { benchmark = null; }
        final B1Session.ShareRequest shareRequest = benchmark;
        if (logsDetail != null) {
            logsDetail.setText(R.string.logs_collecting);
            logsDetail.setTextColor(GREY);
        }
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            java.io.File zip = null;
            String error = null;
            try {
                zip = LogShare.collect(app, shareRequest);
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final java.io.File z = zip;
            final String err = error;
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                if (logsDetail != null) {
                    logsDetail.setText(z != null ? getString(R.string.settings_logs_detail) : getString(R.string.logs_failed, err));
                    logsDetail.setTextColor(z != null ? GREY : RED);
                }
                if (z != null) LogShare.share(this, z);
            });
        }, "logs").start();
    }

    /**
     * GitHub's chooser of what to open: the bug form (ISSUE_TEMPLATE/bug.yml), or Discussions
     * for a question or an idea. Not issues/new with a text, which opens a blank issue past the
     * form. The device's facts reach the report in the logs' device.txt.
     */
    private void feedback() {
        UpdateCheck.open(this, SOURCE + "/issues/new/choose");
    }

    /** This device and app, as a Markdown list: the logs' device.txt. */
    static String device(android.content.Context c) {
        StringBuilder s = new StringBuilder();
        s.append("- iDroid: ").append(UpdateCheck.currentVersion(c)).append('\n');
        s.append("- Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) s.append("- SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        else s.append("- Hardware: ").append(Build.HARDWARE).append('\n');
        s.append("- Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        s.append("- ROM: ").append(Build.DISPLAY).append('\n');
        s.append("- Kernel: ").append(Setup.kernelRelease()).append('\n');
        s.append("- Memory: ").append(Setup.bytes(Setup.totalMemory(c))).append('\n');
        Setup.CpuCheck cpu = Setup.checkCpu();
        String missing = cpu.missingRequired;
        s.append("- CPU: ").append(missing == null ? "ok" : missing.isEmpty() ? "not arm64" : "missing " + missing)
                .append(cpu.emulated == null ? "" : ", in software: " + cpu.emulated).append('\n');
        s.append("- Setup: ").append(Setup.needed(c) ? "not done" : "done")
                .append(", firmware ").append(Kernel.hasFirmware(c) ? "installed" : "not installed").append('\n');
        return s.toString();
    }

    private String version() {
        return UpdateCheck.currentVersion(this);
    }

    // ---- the pieces ----

    private int dp(float v) {
        return ui.dp(v);
    }

    private TextView label(LinearLayout parent, CharSequence s, float sp, int color) {
        return ui.label(parent, s, sp, color);
    }

    private void paragraph(CharSequence s) {
        ui.paragraph(body, s);
    }

    /** A card of rows, with a heading above it if one is given. */
    private LinearLayout group(String heading) {
        return ui.card(body, heading);
    }

    /** A row of a card: its label, a line under it if given (returned, to change), and a chevron. */
    private TextView row(LinearLayout group, String label, String detail, View.OnClickListener click) {
        return ui.row(group, label, detail, click);
    }

    private boolean hasAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            return getString(R.string.licenses_missing, name);
        }
    }

    private void profiles() {
        title.setText(R.string.settings_profiles_header);
        if (hw == null) hw = DeviceProfile.probeHardware(this);
        if (cfg == null) cfg = DeviceProfile.load(this);
        // 1. Live 4-Axis Hardware Summary Banner
        LinearLayout hwCard = heroCard(getString(R.string.settings_hw_header));
        addInfoRow(hwCard, "Device", hw.deviceName);
        addInfoRow(hwCard, "GPU", hw.gpuRenderer + " (" + hw.gpuTier.label + ")");
        addInfoRow(hwCard, "Memory", hw.ramMb + " MB · " + hw.ramTier.label);
        addInfoRow(hwCard, "CPU Topology", hw.cpuTopologySummary());
        addInfoRow(hwCard, "Shader / PSO Cache", Setup.bytes(DeviceProfile.cacheSizeBytes(this))
                + " · " + DeviceProfile.drawnPipelinesCount(this) + " drawn · "
                + DeviceProfile.warmBadCount(this) + " quarantined");
        body.addView(hwCard);

        // 2. Profile Preset Strip
        LinearLayout presetSection = card(getString(R.string.settings_profiles_header));
        TextView presetHint = new TextView(this);
        presetHint.setText(R.string.settings_profiles_desc);
        presetHint.setTextColor(GREY);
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
        body.addView(presetSection);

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
        body.addView(fastCard);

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
                new String[] {"256 MiB", "384 MiB", "512 MiB", "1024 MiB"},
                new String[] {"256", "384", "512", "1024"},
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
                    rebuildProfiles();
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
                    rebuildProfiles();
                });
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        qLp.topMargin = dp(8);
        gpuCard.addView(clearQuarantineBtn, qLp);
        body.addView(gpuCard);

        // 4. Display, VSync & Native Android APIs
        LinearLayout dispCard = card(getString(R.string.settings_display_header));
        addSegmentedRow(dispCard, getString(R.string.setting_refresh_cap),
                new String[] {getString(R.string.setting_refresh_adaptive), "60 Hz", "90 Hz", "120 Hz"},
                new String[] {"0", "60", "90", "120"},
                String.valueOf(cfg.refreshCapHz), val -> {
                    cfg.refreshCapHz = Integer.parseInt(val);
                    DeviceProfile.save(this, cfg);
                    applyLiveNativeTuning();
                    rebuildProfiles();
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
        body.addView(dispCard);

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
        body.addView(sysCard);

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
        logView.setTextColor(GREY);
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
        body.addView(diagCard);

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(0, dp(8), 0, 0);
        Button resetBtn = pillButton(getString(R.string.settings_reset_auto), false, v -> {
            cfg = DeviceProfile.autoDefaults(hw);
            DeviceProfile.save(this, cfg);
            applyLiveNativeTuning();
            render();
            Toast.makeText(this, R.string.settings_reset_done, Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(48));
        resetLp.rightMargin = dp(10);
        footer.addView(resetBtn, resetLp);
        Button applyBtn = pillButton(getString(R.string.settings_apply_restart), true, v -> applyAndRestart());
        applyBtn.setTypeface(Typeface.DEFAULT_BOLD);
        footer.addView(applyBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));
        body.addView(footer);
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
        InstallActivity.picked(this, requestCode, resultCode, data);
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
        rebuildProfiles();
    }

    private void rebuildProfiles() {
        if (page == Page.PROFILES) render();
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
            rebuildProfiles();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(44));
        lp.rightMargin = dp(8);
        parent.addView(b, lp);
    }

    private LinearLayout card(String header) {
        return styledCard(header, false);
    }

    private LinearLayout heroCard(String header) {
        return styledCard(header, true);
    }

    private LinearLayout styledCard(String header, boolean hero) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(hero ? LiquidGlass.heroCard(this, 18f) : LiquidGlass.card(this, 18f));
        c.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        lp.bottomMargin = dp(4);
        c.setLayoutParams(lp);

        TextView h = new TextView(this);
        h.setText(header);
        h.setTextColor(GREEN);
        h.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setPadding(0, 0, 0, dp(8));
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
        k.setTextColor(GREY);
        k.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        row.addView(k, new LinearLayout.LayoutParams(dp(130), LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextColor(WHITE);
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
        if (label != null) {
            TextView title = new TextView(this);
            title.setText(label);
            title.setTextColor(WHITE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setPadding(0, dp(8), 0, dp(6));
            parent.addView(title);
        }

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
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(48));
            lp.rightMargin = dp(8);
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
        t.setTextColor(WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        texts.addView(t);

        TextView sub = new TextView(this);
        sub.setText(subtitle);
        sub.setTextColor(GREY);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        sw.setMinWidth(dp(48));
        sw.setMinHeight(dp(48));
        sw.setContentDescription(label);
        sw.setThumbTintList(ColorStateList.valueOf(checked ? GREEN : 0xFFB5BCB7));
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
        b.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        b.setTextColor(active ? Color.BLACK : WHITE);
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setBackground(LiquidGlass.pill(this, active));
        SpringMotion.attachPressScale(b);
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

}
