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
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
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
    private enum Page { MAIN, DEVICE, DISPLAY, CONTROLS, APPS, HARDWARE, LANGUAGE, SUPPORT, ABOUT, LICENSES, TEXT, PROFILES, MAC_DESKTOP }

    private static final int REQ_IMPORT_DRIVER = 301;
    private static final int REQ_IMPORT_SHADER_PACK = 302;
    private static final int REQ_IMPORT_CALIBRATION = 303;
    private static final int REQ_SAVE_REPORT = 304;
    private static final int REQ_SAVE_LOGS = 305;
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
    private boolean showDesktopSetup;
    private boolean resumedOnce;
    private boolean micEnabled;
    private boolean restartingMac;
    private Boolean padZoomShown;  // the routing the iPad switch shows, so a resume can re-read it
    private String lastMacDisplayDesc = "";
    private TextView back, title;
    private LinearLayout body;
    private ScrollView scroll;
    private TextView updateDetail, logsDetail, desktopDetail, macTouchDetail;
    private final BootDiagnostics diagnostics = new BootDiagnostics();
    private AlertDialog crashes;
    private static final int REQUEST_LAN = 37;
    private static final String LAN = "android.permission.ACCESS_LOCAL_NETWORK"; // API 37 symbol, literal for older compile jars
    private TextView lanDetail, locationDetail;
    private DisplayManager displayManager;
    private android.content.SharedPreferences panelPrefs;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener panelPrefListener =
            (prefs, key) -> {
                if (PanelView.MAC_TRACKPAD.equals(key)) refreshMacTouchIfVisible();
                // The iPad's Panel zoom can change from the panel's own zoom button: keep the
                // switch and its explanation in step while Settings is open.
                if (PanelView.PAD_ZOOM.equals(key) && page == Page.CONTROLS) render();  // the switch follows the panel's zoom button
            };
    private final DisplayManager.DisplayListener desktopDisplayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) { refreshDesktopIfVisible(); }
        @Override public void onDisplayRemoved(int displayId) { refreshDesktopIfVisible(); }
        @Override public void onDisplayChanged(int displayId) { refreshDesktopIfVisible(); }
    };

    private void refreshDesktopIfVisible() {
        if (isFinishing() || isDestroyed() || Device.current(this) != Device.MAC) return;
        if (page == Page.MAIN) {
            if (desktopDetail != null) desktopDetail.setText(desktopSummary());
            return;
        }
        if (page == Page.MAC_DESKTOP) {
            String desc = describeDisplay(MacExternalDisplay.pickDisplay(this));
            if (!desc.equals(lastMacDisplayDesc)) render();
        }
    }

    private void refreshMacTouchIfVisible() {
        if (isFinishing() || isDestroyed() || Device.current(this) != Device.MAC) return;
        if (page == Page.CONTROLS && macTouchDetail != null) {
            boolean trackpad = getSharedPreferences("panel", MODE_PRIVATE).getBoolean(PanelView.MAC_TRACKPAD, false);
            macTouchDetail.setText(trackpad ? R.string.settings_mac_trackpad : R.string.settings_mac_touchscreen);
        }
    }

    private final HostPrivilege.Listener privilegeListener = tier ->
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed() && page == Page.MAIN) render();
            });

    @Override protected void onStart() {
        super.onStart();
        diagnostics.resume();
        HostPrivilege.addListener(privilegeListener);
        if (Device.current(this) == Device.MAC) {
            if (displayManager == null) displayManager = getSystemService(DisplayManager.class);
            if (displayManager != null) {
                displayManager.registerDisplayListener(desktopDisplayListener, new Handler(Looper.getMainLooper()));
            }
        }
        if (panelPrefs == null) panelPrefs = getSharedPreferences("panel", MODE_PRIVATE);
        panelPrefs.registerOnSharedPreferenceChangeListener(panelPrefListener);
        if (Device.current(this) == Device.MAC) refreshMacTouchIfVisible();
    }

    @Override protected void onResume() {
        super.onResume();
        if (!isFinishing() && AppLanguage.needsRefresh(this)) {
            recreate();
            return;
        }
        if (resumedOnce && page == Page.HARDWARE && Device.current(this) == Device.PHONE
                && micEnabled != MicLink.enabled(this)) render();
        // The preference listener is unregistered on stop: a routing changed from the panel
        // while this task was away is not replayed, so re-read it here.
        if (resumedOnce && page == Page.CONTROLS && Device.current(this) == Device.PAD
                && padZoomShown != null
                && padZoomShown != getSharedPreferences("panel", MODE_PRIVATE).getBoolean(PanelView.PAD_ZOOM, true))
            render();
        if (resumedOnce && Device.current(this) == Device.MAC) {
            if (page == Page.MAIN || page == Page.CONTROLS) {
                if (desktopDetail != null) desktopDetail.setText(desktopSummary());
                refreshMacTouchIfVisible();
            } else if (page == Page.MAC_DESKTOP && !isFinishing() && !isDestroyed()) render();
        }
        if (lanDetail != null) lanDetail.setText(lanSummary());
        if (locationDetail != null) locationDetail.setText(locationSummary());
        resumedOnce = true;
    }

    @Override protected void onStop() {
        HostPrivilege.removeListener(privilegeListener);
        diagnostics.pause();
        if (displayManager != null) displayManager.unregisterDisplayListener(desktopDisplayListener);
        if (panelPrefs != null) panelPrefs.unregisterOnSharedPreferenceChangeListener(panelPrefListener);
        if (crashes != null) crashes.dismiss();
        super.onStop();
    }
    private boolean checking, collecting, shuttingDown;
    /** Cache file awaiting the save-document picker; survives recreation via saved state. */
    private String pendingSaveName;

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
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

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
            if (!available(page)) page = Page.MAIN;  // the device may be another by now
            textAsset = saved.getString("text");
            showDesktopSetup = saved.getBoolean("desktop_setup", false);
            pendingSaveName = saved.getString("pending_save");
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
        out.putBoolean("desktop_setup", showDesktopSetup);
        out.putString("pending_save", pendingSaveName);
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
            case LICENSES: go(Page.ABOUT, false); return;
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
        if (isFinishing() || isDestroyed()) return;  // a preference change can outlive the page
        body.removeAllViews();
        locationDetail = lanDetail = null;
        updateDetail = logsDetail = desktopDetail = macTouchDetail = null;
        padZoomShown = null;
        switch (page) {
            case MAIN: main(); break;
            case DEVICE: device(); break;
            case DISPLAY: display(); break;
            case CONTROLS: controls(); break;
            case APPS: apps(); break;
            case HARDWARE: hardware(); break;
            case LANGUAGE: language(); break;
            case SUPPORT: support(); break;
            case ABOUT: about(); break;
            case LICENSES: licenses(); break;
            case TEXT: text(); break;
            case PROFILES: profiles(); break;
            case MAC_DESKTOP: macDesktop(); break;
        }
    }

    // ---- the pages ----

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == REQUEST_LAN && results.length > 0) {
            getSharedPreferences("panel", MODE_PRIVATE).edit().putBoolean("lanAsked", true).apply();
            if (lanDetail != null) lanDetail.setText(lanSummary());
        } else if (request == MicLink.REQUEST) {
            boolean granted = results.length > 0 &&
                    results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            MicLink.toggle(this, granted);
            render();
            if (!granted && results.length > 0 && !isFinishing() && !isDestroyed()
                    && !shouldShowRequestPermissionRationale(android.Manifest.permission.RECORD_AUDIO)) {
                new AlertDialog.Builder(this).setTitle(R.string.mic_input).setMessage(R.string.mic_denied)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.settings_title, (dialog, which) -> {
                            try {
                                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        android.net.Uri.fromParts("package", getPackageName(), null)));
                            } catch (ActivityNotFoundException e) {
                                openSettingsAction(Settings.ACTION_SETTINGS);
                            }
                        }).show();
            }
        }
    }

    /** Whether a page has anything to show for the device that runs: asked before a row leads to it, and of a page restored. */
    private boolean available(Page p) {
        Device current = Device.current(this);
        switch (p) {
            case CONTROLS: return current != Device.WATCH;
            case APPS: return current.ios();
            case HARDWARE: return current.ios() || Build.VERSION.SDK_INT >= 37;
            case MAC_DESKTOP: return current == Device.MAC;
            default: return true;
        }
    }

    /** The categories, a page each: a control has one home, on the page of what it is for. */
    private void main() {
        title.setText(R.string.settings_title);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        row(g, getString(R.string.settings_device), current.name + " · " + current.system + " " + current.version,
                v -> go(Page.DEVICE));
        if (current == Device.MAC)
            desktopDetail = row(g, getString(R.string.mac_desktop_title), desktopSummary(), v -> go(Page.MAC_DESKTOP));
        row(g, getString(R.string.settings_cat_display), null, v -> go(Page.DISPLAY));
        if (available(Page.CONTROLS))
            row(g, getString(R.string.settings_cat_controls), null, v -> go(Page.CONTROLS));
        if (available(Page.APPS))
            row(g, getString(R.string.settings_cat_apps), null, v -> go(Page.APPS));
        if (available(Page.HARDWARE))
            row(g, getString(R.string.settings_cat_hardware), null, v -> go(Page.HARDWARE));
        cfg = DeviceProfile.load(this);
        row(g, getString(R.string.settings_profiles_header),
                cfg.preset.name() + " · " + (cfg.refreshCapHz == 0
                        ? getString(R.string.setting_refresh_adaptive)
                        : cfg.refreshCapHz + " Hz"),
                v -> go(Page.PROFILES));
        row(g, getString(R.string.settings_language), AppLanguage.summary(this), v -> go(Page.LANGUAGE));
        g = group(null);
        row(g, getString(R.string.settings_cat_support), null, v -> go(Page.SUPPORT));
        row(g, getString(R.string.settings_cat_about), getString(R.string.settings_version, version()), v -> go(Page.ABOUT));
        if (!deleting && Kernel.trash(this).exists())
            finishDeleting(null);  // what a deletion the app was ended in left
        g = group(null);
        row(g, getString(R.string.settings_shutdown_all), getString(R.string.settings_shutdown_all_detail),
                v -> confirmShutdownAll());
    }

    private void device() {
        title.setText(R.string.settings_device);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        for (Device d : Device.listed()) {
            boolean now = d == current;
            String detail = d.system + " " + d.version + (now ? " · " + getString(R.string.settings_device_current) : "");
            row(g, d.name, detail, v -> { if (!now) switchTo(d); });
        }
        if ((current == Device.PHONE && current.installed(this)) || current == Device.WATCH) g = group(null);
        if (current == Device.PHONE && current.installed(this))
            row(g, getString(R.string.safe_start), getString(R.string.safe_detail), v -> safeStart());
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
        g = group(getString(R.string.settings_advanced));
        String customSerial = Kernel.serial(this);
        String serialDetail = customSerial != null
                ? customSerial
                : getString(R.string.settings_serial_default, Kernel.defaultSerial(this));
        row(g, getString(R.string.settings_serial), serialDetail, v -> editSerial());
        ui.row(g, getString(R.string.settings_download_connections),
                FirmwareConnectionChooser.label(this, FirmwareConnectionChooser.get(this)),
                R.string.settings_download_connections_help,
                v -> FirmwareConnectionChooser.show(this, ui, this::render));
        if (Device.current(this) == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            String key = SileoBootstrap.ENABLED + Device.current(this).model;
            java.io.File home = Kernel.home(this);
            // Neither is in the APK: the setting is on once they are installed or downloaded.
            boolean sileoThere = SileoBootstrap.isInstalled(new java.io.File(home, "root"))
                    || SileoDownload.ready(SileoDownload.dir(home));
            boolean sileoOn = sileoThere && prefs.getBoolean(key, false);
            String tweaksKey = SileoBootstrap.TWEAKS_ENABLED + Device.current(this).model;
            boolean tweaksOn = sileoOn && prefs.getBoolean(tweaksKey, false);
            LinearLayout jbGroup = group(null);
            ui.switchRow(jbGroup, getString(R.string.settings_sileo),
                    getString(R.string.settings_sileo_detail), sileoOn,
                    (button, checked) -> {
                        if (!checked) {
                            prefs.edit().putBoolean(key, false).putBoolean(tweaksKey, false).apply();
                            button.post(this::render);
                            return;
                        }
                        button.setChecked(false);
                        Dialogs.builder(this)
                                .setTitle(R.string.settings_sileo_confirm)
                                .setMessage(R.string.settings_sileo_warning)
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.settings_sileo_enable, (dialog, which) -> {
                                    if (sileoThere) {
                                        prefs.edit().putBoolean(key, true).apply();
                                        render();
                                    } else {
                                        downloadSileo(home, prefs, key);
                                    }
                                }).show();
                    });
            if (sileoOn) {
                ui.switchRow(jbGroup, getString(R.string.settings_tweaks),
                        getString(R.string.settings_tweaks_detail), tweaksOn,
                        (button, checked) -> {
                            if (!checked) {
                                prefs.edit().putBoolean(tweaksKey, false).apply();
                                return;
                            }
                            button.setChecked(false);
                            Dialogs.builder(this)
                                    .setTitle(R.string.settings_tweaks_confirm)
                                    .setMessage(R.string.settings_tweaks_warning)
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .setPositiveButton(R.string.settings_tweaks_enable, (dialog, which) -> {
                                        prefs.edit().putBoolean(tweaksKey, true).apply();
                                        render();
                                    }).show();
                        });
            }
            ui.footer(jbGroup, Device.current(this).words(getString(R.string.display_next_boot)));
        }
        boolean installed = false;
        for (Device d : Device.listed()) installed |= d.installed(this);
        if (installed)
            row(group(null), getString(R.string.settings_delete_system), getString(R.string.settings_delete_system_detail),
                    v -> deleteSystem());
    }

    /** Fetches the bootstrap and Sileo from their projects; the setting goes on when both are there. */
    private void downloadSileo(java.io.File home, android.content.SharedPreferences prefs, String key) {
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        android.app.AlertDialog progress = Dialogs.builder(this)
                .setTitle(R.string.settings_sileo)
                .setMessage(getString(R.string.settings_sileo_downloading, 0))
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel, (dialog, which) -> cancelled.set(true))
                .show();
        java.io.File fwprep = new java.io.File(getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        String agent = "iDroid/" + UpdateCheck.currentVersion(this);
        new Thread(() -> {
            String error = null;
            try {
                int[] shown = {0};
                SileoDownload.fetch(SileoDownload.items(fwprep), SileoDownload.dir(home),
                        SileoDownload.https(agent), (done, total) -> {
                            int percent = (int) (done * 100 / total);
                            if (percent == shown[0]) return;
                            shown[0] = percent;
                            runOnUiThread(() -> progress.setMessage(
                                    getString(R.string.settings_sileo_downloading, percent)));
                        }, cancelled);
            } catch (java.io.IOException e) {
                error = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            String failure = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                progress.dismiss();
                if (failure == null) {
                    prefs.edit().putBoolean(key, true).apply();
                    render();
                } else if (!cancelled.get()) {
                    Dialogs.builder(this)
                            .setTitle(R.string.settings_sileo)
                            .setMessage(getString(R.string.settings_sileo_download_failed, failure))
                            .setPositiveButton(android.R.string.ok, null)
                            .show();
                }
            });
        }, "sileo-download").start();
    }

    private void display() {
        title.setText(R.string.settings_cat_display);
        Device current = Device.current(this);
        LinearLayout g;
        if (Device.current(this) == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences(PhoneDisplay.PREFS, MODE_PRIVATE);
            // Resolved exactly as boot resolves it: a fresh Tier 1 install shows
            // the 2x it will boot at, not a nominal 3x (plan Package 5).
            PhoneDisplay display = DeviceProfile.effectivePhoneDisplay(this, DeviceProfile.load(this));
            LinearLayout screen = group(getString(R.string.phone_display));
            row(screen, getString(R.string.phone_zoom), pointsLabel(display.points),
                    v -> chooseDisplay(prefs, display, true));
            row(screen, getString(R.string.phone_quality), qualityLabel(display),
                    v -> chooseDisplay(prefs, display, false));
            // The default is worth knowing only while these still are; a choice just made says what it takes.
            ui.footer(screen, hint != null ? hint : getString(R.string.display_next_boot));
            ui.switchRow(group(null), getString(R.string.phone_pixel_perfect),
                    getString(R.string.phone_pixel_perfect_detail),
                    prefs.getBoolean(PhoneDisplay.PIXEL_PERFECT, false),
                    (button, checked) -> prefs.edit().putBoolean(PhoneDisplay.PIXEL_PERFECT, checked).apply());
            android.content.SharedPreferences islandPrefs = getSharedPreferences("panel", MODE_PRIVATE);
            String cutoutLabel = getString(R.string.settings_island);
            String[] cutouts = {getString(R.string.settings_island_off), getString(R.string.settings_island_island),
                    getString(R.string.settings_island_notch)};
            String[] cutoutStyles = {"off", "island", "notch"};
            int cutoutNow = PanelView.cutoutStyle(islandPrefs);
            LinearLayout cutoutGroup = group(null);
            row(cutoutGroup, cutoutLabel, cutouts[cutoutNow], v -> {
                ui.choose(cutoutLabel, cutouts, cutoutNow, which -> {
                    if (which == cutoutNow) return;
                    islandPrefs.edit().putString(PanelView.NOTCH_STYLE, cutoutStyles[which]).apply();
                    render();
                });
            });
            ui.footer(cutoutGroup, getString(R.string.settings_island_note));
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
        if (current == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            ui.switchRow(g, getString(R.string.panel_guest), getString(R.string.panel_guest_detail),
                    prefs.getBoolean(WindowBrightness.GUEST, false),
                    (button, checked) -> {
                        prefs.edit().putBoolean(WindowBrightness.GUEST, checked).apply();
                        MainActivity.refreshBrightnessFromPrefs();
                    });
        }
        Gpu.RefreshMode refresh = Gpu.RefreshMode.current(this);
        LinearLayout rate = group(null);
        ui.row(rate, getString(R.string.settings_refresh), getString(refresh.detail),
                R.string.settings_refresh_help, v -> chooseRefreshMode(refresh));
        ui.footer(rate, Device.current(this).words(getString(R.string.display_next_boot)));
        if (Gpu.cpuChosen(this)) {
            // Chosen in the guide, where the GPU could not draw for iOS: turned off from here.
            LinearLayout cpu = group(null);
            ui.switchRow(cpu, getString(R.string.settings_cpu_rendering),
                    Device.current(this).words(getString(R.string.settings_cpu_rendering_detail)).toString(), true,
                    (button, checked) -> Gpu.chooseCpu(this, checked));
            ui.footer(cpu, Device.current(this).words(getString(R.string.display_next_boot)));
        }
        g = group(null);
        ui.switchRow(g, getString(R.string.settings_performance),
                getString(R.string.settings_performance_detail), PerformanceOverlay.enabled(this),
                (button, checked) -> PerformanceOverlay.setEnabled(this, checked));
        if (Gpu.carriesTurnip(this)) {
            Gpu.DriverMode driver = Gpu.DriverMode.current(this);
            Gpu.TurnipMode mode = Gpu.TurnipMode.current(this);
            LinearLayout gpu = group(getString(R.string.settings_advanced_graphics));
            row(gpu, getString(R.string.settings_gpu_driver), getString(driver.label),
                    v -> chooseDriverMode(driver));
            ui.row(gpu, getString(R.string.settings_turnip_mode),
                    getString(R.string.settings_turnip_detail, getString(mode.label)),
                    R.string.settings_turnip_help, v -> chooseTurnipMode(mode));
            ui.footer(gpu, Device.current(this).words(getString(R.string.display_next_boot)));
        }
    }

    private void controls() {
        title.setText(R.string.settings_cat_controls);
        Device current = Device.current(this);
        LinearLayout g = current == Device.MAC ? null : group(null);
        if (current == Device.PHONE) {
            row(g, getString(R.string.nav_title), getString(R.string.nav_detail), v -> {
                startActivity(new android.content.Intent(this, MainActivity.class)
                        .setAction(GuestQuickActions.ACTION)
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                | android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                                | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP));
            });
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            ui.switchRow(g, getString(R.string.nav_button), getString(R.string.nav_button_detail),
                    prefs.getBoolean(QuickButton.ENABLED, false),
                    (button, checked) -> prefs.edit().putBoolean(QuickButton.ENABLED, checked).apply());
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
            boolean room = prefs.getBoolean(MainActivity.STATUS_ROOM, false);
            ui.switchRow(g, getString(R.string.settings_status_room),
                    getString(room ? R.string.settings_status_room_on : R.string.settings_status_room_off), room,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.STATUS_ROOM, checked).apply();
                        button.post(this::render);
                    });
        }
        if (current == Device.PHONE) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            ui.switchRow(g, getString(R.string.stop_on_remove), getString(R.string.stop_on_remove_detail),
                    prefs.getBoolean(BackgroundService.STOP_ON_REMOVE, false),
                    (button, checked) -> prefs.edit().putBoolean(BackgroundService.STOP_ON_REMOVE, checked).apply());
        }
        if (current == Device.PAD) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            boolean on = prefs.getBoolean(PanelView.PAD_ZOOM, true);
            padZoomShown = on;
            ui.switchRow(g, getString(R.string.settings_pad_zoom),
                    getString(on ? R.string.settings_pad_zoom_on : R.string.settings_pad_zoom_off), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(PanelView.PAD_ZOOM, checked).apply();
                        button.post(this::render);  // refresh the explanation (not inside the switch's own callback)
                    });
        }
        if (current == Device.MAC) {
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            String label = getString(R.string.settings_mac_touch);
            String[] modes = {getString(R.string.settings_mac_touchscreen), getString(R.string.settings_mac_trackpad)};
            LinearLayout input = group(null);
            macTouchDetail = row(input, label,
                    modes[prefs.getBoolean(PanelView.MAC_TRACKPAD, false) ? 1 : 0], v -> {
                        int currentSelected = prefs.getBoolean(PanelView.MAC_TRACKPAD, false) ? 1 : 0;
                        ui.choose(label, modes, currentSelected, which -> {
                            boolean wantTrackpad = which == 1;
                            if (wantTrackpad == prefs.getBoolean(PanelView.MAC_TRACKPAD, false)) return;
                            prefs.edit().putBoolean(PanelView.MAC_TRACKPAD, wantTrackpad).apply();
                            render();
                        });
                    });
            boolean kbButton = prefs.getBoolean(MacControls.PREF_KEYBOARD_BUTTON, true);
            ui.switchRow(input, getString(R.string.settings_mac_keyboard_button),
                    getString(R.string.settings_mac_keyboard_button_detail), kbButton,
                    (button, checked) -> prefs.edit().putBoolean(MacControls.PREF_KEYBOARD_BUTTON, checked).apply());
            boolean topHandle = prefs.getBoolean(MacControls.PREF_TOP_HANDLE, true);
            ui.switchRow(input, getString(R.string.settings_mac_top_handle),
                    getString(R.string.settings_mac_top_handle_detail), topHandle,
                    (button, checked) -> prefs.edit().putBoolean(MacControls.PREF_TOP_HANDLE, checked).apply());
            ui.footer(input, getString(R.string.settings_mac_touch_external));
        }
    }

    private void apps() {
        title.setText(R.string.settings_cat_apps);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        row(g, getString(R.string.ipa_pick), getString(R.string.ipa_pick_detail, current.system),
                v -> InstallActivity.pick(this));
        row(g, getString(R.string.ipa_history), getString(R.string.ipa_history_detail),
                v -> { Installer.recover(this); InstallHistory.show(this); });
        row(g, getString(R.string.share_install), getString(current == Device.PAD ? R.string.share_detail_pad : R.string.share_detail),
                v -> Installer.manageHelper(this, current));
        if (current == Device.PHONE)
            row(g, getString(R.string.clip_title), getString(R.string.clip_detail), v -> GuestClipboard.menu(this));
        row(g, getString(R.string.folder_title), getString(R.string.folder_detail),
                v -> AndroidFolder.choose(this, current));
    }

    private void hardware() {
        title.setText(R.string.settings_cat_hardware);
        Device current = Device.current(this);
        LinearLayout g;
        if (current == Device.PHONE) {
            g = group(null);
            android.content.SharedPreferences prefs = getSharedPreferences("panel", MODE_PRIVATE);
            ui.switchRow(g, getString(R.string.settings_camera), getString(R.string.settings_camera_detail),
                    prefs.getBoolean(CameraLink.ENABLED, true),
                    (button, checked) -> prefs.edit().putBoolean(CameraLink.ENABLED, checked).apply());
            if (prefs.getBoolean(CameraLink.HAS_WIDE, false))
                ui.switchRow(g, getString(R.string.camera_wide), getString(R.string.camera_wide_detail),
                        prefs.getBoolean(CameraLink.PREFER_WIDE, false),
                        (button, checked) -> prefs.edit().putBoolean(CameraLink.PREFER_WIDE, checked).apply());
            boolean optedIn = MicLink.optedIn(this);
            micEnabled = MicLink.enabled(this);
            ui.switchRow(g, getString(R.string.mic_input),
                    getString(!optedIn ? R.string.mic_disabled :
                            micEnabled ? R.string.mic_enabled : R.string.mic_revoked), optedIn,
                    (button, checked) -> {
                        MicLink.toggle(this, checked);
                        button.post(this::render);
                    });
            boolean on = prefs.getBoolean(MainActivity.AUDIO_EFFECTS, false);
            ui.switchRow(g, getString(R.string.settings_audio_effects),
                    getString(on ? R.string.settings_audio_effects_on
                            : R.string.settings_audio_effects_off), on,
                    (button, checked) -> {
                        prefs.edit().putBoolean(MainActivity.AUDIO_EFFECTS, checked).apply();
                        button.post(this::render);
                    });
        }
        if (Device.current(this).ios()) {
            LinearLayout priv = group(null);
            ui.row(priv, getString(R.string.settings_privilege), privilegeStatusText(),
                    R.string.settings_privilege_help, v -> choosePrivilegeMode());
        }
        g = group(null);
        if (current.ios())
            locationDetail = row(g, getString(R.string.location_access), getString(locationSummary()),
                    v -> appPermissions());
        if (Build.VERSION.SDK_INT >= 37) {
            lanDetail = row(g, getString(R.string.net_lan), getString(lanSummary()), v -> manageLan());
        }
    }

    private void language() {
        title.setText(R.string.settings_language);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        row(g, getString(R.string.settings_language_app), AppLanguage.summary(this), v -> chooseLanguage());
        if (current.ios())
            row(g, getString(R.string.settings_language_guest), AppLanguage.guestSummary(this), v -> chooseGuestLanguage());
        ui.footer(g, getString(current.ios() ? R.string.settings_language_guest_note : R.string.settings_language_note));
    }

    private void support() {
        title.setText(R.string.settings_cat_support);
        Device current = Device.current(this);
        LinearLayout g = group(null);
        row(g, getString(R.string.settings_feedback), getString(R.string.settings_feedback_detail), v -> feedback());
        logsDetail = ui.row(g, getString(R.string.settings_logs), getString(R.string.settings_logs_detail),
                R.string.settings_logs_help, v -> shareLogs());
        row(g, getString(R.string.logs_text), getString(R.string.logs_text_detail), v -> previewLogs());
        if (collecting) logsDetail.setText(R.string.logs_collecting);
        g = group(getString(R.string.settings_developer_diagnostics));
        row(g, getString(R.string.settings_copy_summary), getString(R.string.settings_copy_summary_detail),
                v -> copySummary());
        row(g, getString(R.string.settings_save_report), getString(R.string.settings_save_report_detail),
                v -> saveReport());
        row(g, getString(R.string.settings_save_logs), getString(R.string.settings_save_logs_detail),
                v -> saveLogs());
        String lastError = DiagnosticsStore.readError(Kernel.home(this));
        row(g, getString(R.string.settings_last_error),
                lastError == null ? getString(R.string.settings_last_error_none)
                        : getString(R.string.settings_last_error_detail, lastError.replace("\n", "; ")),
                v -> showLastError());
        if (current.ios())
            row(g, getString(R.string.net_check), getString(R.string.net_check_detail),
                    v -> NetworkCheck.show(this, current));
        row(g, getString(R.string.diag_title), null, v -> diagnostics.show(this));
        row(g, getString(R.string.exit_title), getString(R.string.exit_detail), v -> ExitReport.preview(this));
        if (Device.current(this).ios())
            row(g, getString(R.string.crashes_title), getString(R.string.crashes_detail), v -> showCrashes());
    }

    private void chooseLanguage() {
        String[] labels = AppLanguage.labels(this);
        ui.choose(getString(R.string.settings_language), labels, AppLanguage.selected(this), which -> {
            AppLanguage.save(this, AppLanguage.TAGS[which]);
            IosFiles.rootsChanged(this);
            recreate();
        });
    }

    private void chooseGuestLanguage() {
        String[] labels = AppLanguage.guestLabels(this);
        ui.choose(getString(R.string.settings_language_guest), labels, AppLanguage.guestSelected(this), which -> {
            AppLanguage.saveGuest(this, AppLanguage.TAGS[which]);
            render();
        });
    }

    private String privilegeModeLabel(HostPrivilege.Mode mode) {
        switch (mode) {
            case OFF: return getString(R.string.settings_priv_mode_off);
            case SHIZUKU: return getString(R.string.settings_priv_mode_shizuku);
            case ROOT: return getString(R.string.settings_priv_mode_root);
            default: return getString(R.string.settings_priv_mode_auto);
        }
    }

    private String privilegeStatusText() {
        HostPrivilege.Mode mode = HostPrivilege.getMode(this);
        if (mode == HostPrivilege.Mode.OFF) return getString(R.string.settings_priv_status_off);
        switch (HostPrivilege.activeTier()) {
            case DIRECT_ROOT:
                return getString(R.string.settings_priv_status_root);
            case SHIZUKU_ROOT:
                return getString(R.string.settings_priv_status_shizuku_root);
            case SHIZUKU_ADB:
                return getString(R.string.settings_priv_status_shizuku_adb);
            default:
                return getString(R.string.settings_priv_status_waiting, privilegeModeLabel(mode));
        }
    }

    private void choosePrivilegeMode() {
        HostPrivilege.Mode[] modes = {
                HostPrivilege.Mode.OFF,
                HostPrivilege.Mode.AUTO,
                HostPrivilege.Mode.SHIZUKU,
                HostPrivilege.Mode.ROOT
        };
        String[] labels = new String[modes.length];
        HostPrivilege.Mode cur = HostPrivilege.getMode(this);
        int selected = 1;
        for (int i = 0; i < modes.length; i++) {
            labels[i] = privilegeModeLabel(modes[i]);
            if (modes[i] == cur) selected = i;
        }
        ui.choose(getString(R.string.settings_privilege), labels, selected, which -> {
            HostPrivilege.setMode(this, modes[which], true);
            render();
        });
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

    private void chooseDriverMode(Gpu.DriverMode current) {
        Gpu.DriverMode[] modes = Gpu.DriverMode.values();
        String[] labels = new String[modes.length];
        for (int i = 0; i < modes.length; i++) labels[i] = getString(modes[i].label);
        ui.choose(getString(R.string.settings_gpu_driver), labels, current.ordinal(), which -> {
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

    /** Edits the serial number reported to the guest OS (Settings > General > About). */
    private void editSerial() {
        String system = Device.current(this).system;
        String defaultSerial = Kernel.defaultSerial(this);
        String current = Kernel.serial(this);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(8), dp(24), dp(4));
        label(content, getString(R.string.settings_serial_detail, system, defaultSerial), 14, GREY);
        android.widget.EditText edit = new android.widget.EditText(this);
        edit.setSingleLine(true);
        edit.setTypeface(Typeface.MONOSPACE);
        edit.setTextColor(WHITE);
        edit.setHintTextColor(GREY);
        edit.setHint(defaultSerial);
        edit.setBackgroundResource(R.drawable.dialog_input_bg);
        int fieldPad = dp(14);
        edit.setPadding(fieldPad, dp(12), fieldPad, dp(12));
        edit.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        edit.setFilters(new android.text.InputFilter[] {
                new android.text.InputFilter.LengthFilter(Kernel.MAX_SERIAL_LENGTH)
        });
        if (current != null) {
            edit.setText(current);
            edit.setSelection(current.length());
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        content.addView(edit, lp);

        AlertDialog dialog = Dialogs.builder(this)
                .setTitle(R.string.settings_serial)
                .setView(content)
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.settings_serial_random, null)
                .setPositiveButton(android.R.string.ok, null)
                .create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                String generated = Kernel.randomSerial();
                edit.setError(null);
                edit.setText(generated);
                edit.setSelection(generated.length());
            });
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                String raw = edit.getText().toString().trim();
                if (!raw.isEmpty() && !Kernel.isValidSerial(raw)) {
                    edit.setError(getString(R.string.settings_serial_invalid));
                    return;
                }
                String before = Kernel.effectiveSerial(this);
                try {
                    Kernel.setSerial(this, raw);
                } catch (IOException | IllegalArgumentException e) {
                    android.widget.Toast.makeText(this,
                            getString(R.string.settings_serial_failed, String.valueOf(e.getMessage())),
                            android.widget.Toast.LENGTH_LONG).show();
                    return;
                }
                String after = Kernel.effectiveSerial(this);
                dialog.dismiss();
                render();
                if (before.equals(after)) return;
                if (Kernel.hasFirmware(this) && !DownloadService.running() && !Installer.busy()) {
                    offerSerialRestart(system);
                } else {
                    android.widget.Toast.makeText(this, getString(R.string.settings_serial_saved, system),
                            android.widget.Toast.LENGTH_LONG).show();
                }
            });
        });
        dialog.show();
    }

    private void offerSerialRestart(String system) {
        Dialogs.danger(Dialogs.builder(this)
                .setTitle(getString(R.string.settings_serial_restart, system))
                .setMessage(getString(R.string.settings_serial_restart_detail, system))
                .setNegativeButton(R.string.update_later, null)
                .setPositiveButton(R.string.settings_serial_restart_now, (dialog, which) -> {
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        Kernel.restart(app);
                        runOnUiThread(() -> {
                            startActivity(new android.content.Intent(app, MainActivity.class)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                            | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
                            finish();
                        });
                    }, "restart guest").start();
                })
                .show());
    }

    /**
     * Stops every running iDroid system and closes the app so Android can reclaim all of its
     * memory. Not while a firmware is downloaded or installed, as for a switch.
     */
    private void confirmShutdownAll() {
        if (shuttingDown) return;
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        Dialogs.danger(Dialogs.builder(this)
                .setTitle(R.string.settings_shutdown_all_confirm)
                .setMessage(R.string.settings_shutdown_all_confirm_detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_shutdown_all_action, (dialog, which) -> shutdownAll())
                .show());
    }

    private void shutdownAll() {
        if (shuttingDown) return;
        shuttingDown = true;
        LocationLink.stop(this);
        new Thread(() -> {
            Kernel.shutdownAll();
            runOnUiThread(() -> {
                MainActivity.closeTask();
                if (!isFinishing() && !isDestroyed()) finishAndRemoveTask();
                // finishAndRemoveTask removes the tasks, but Android may keep the process
                // cached; end it after the activities are gone so no iDroid memory stays.
                new Handler(Looper.getMainLooper()).postDelayed(
                        () -> android.os.Process.killProcess(android.os.Process.myPid()), 300);
            });
        }, "shutdown-all").start();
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
        Dialogs.builder(this)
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

    /** Whether a system is being deleted (deleteSystem), on the main thread. */
    private static boolean deleting;

    /**
     * A device's system deleted, to free its storage (tiann/iDroid#1291): one of those
     * installed, after asking, since its apps and data go with it. Not while a firmware is
     * downloaded or installed, as for a switch.
     */
    private void deleteSystem() {
        if (deleting) return;  // it says when it is done
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (Installer.busy()) {  // an IPA unpacked into a root: the deletion would wait for it
            android.widget.Toast.makeText(this, R.string.settings_delete_system_installing, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        java.util.List<Device> installed = new java.util.ArrayList<>();
        for (Device d : Device.listed()) if (d.installed(this)) installed.add(d);
        String[] names = new String[installed.size()];
        for (int i = 0; i < names.length; i++) {
            Device d = installed.get(i);
            names[i] = d.name + " · " + d.system + " " + d.version;
        }
        Dialogs.builder(this)
                .setTitle(R.string.settings_delete_system_choose)
                .setItems(names, (dialog, which) -> confirmDelete(installed.get(which)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void confirmDelete(Device d) {
        boolean now = d == Device.current(this);
        Dialogs.danger(Dialogs.builder(this)
                .setTitle(getString(R.string.settings_delete_system_confirm, d.system, d.name))
                .setMessage(getString(R.string.settings_delete_system_confirm_detail, d.name)
                        + (now ? "\n\n" + getString(R.string.settings_delete_system_running, d.name) : ""))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.settings_delete_system_delete, (dialog, which) -> {
                    if (DownloadService.running() || deleting) return;
                    if (Installer.busy()) {  // an IPA came while the dialog was open
                        android.widget.Toast.makeText(this, R.string.settings_delete_system_installing, android.widget.Toast.LENGTH_LONG).show();
                        return;
                    }
                    deleting = true;
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        // Between the IPA worker's tasks: none is unpacking into this root as it
                        // goes, and the ones after leave it alone.
                        boolean moved;
                        try {
                            moved = Installer.between(() -> Kernel.deleteSystem(app, d));
                        } catch (Exception e) {
                            android.util.Log.e("iDroid", "cannot delete the system of " + d.name, e);
                            moved = false;
                        }
                        final boolean all = moved;
                        runOnUiThread(() -> {
                            if (now) {
                                // The app opens again at the guide's firmware step: this device went
                                // through the steps before it already. A root that could not be moved
                                // is still there to boot, as after a switch.
                                android.content.Intent open = d.installed(app)
                                        ? new android.content.Intent(app, MainActivity.class)
                                        : new android.content.Intent(app, SetupActivity.class).putExtra(SetupActivity.FIRMWARE_STEP, true);
                                startActivity(open.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                                        | android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK));
                                finish();
                            } else if (!isFinishing() && !isDestroyed()) {
                                render();
                            }
                            deleting = false;
                            finishDeleting(all ? null : app.getString(R.string.settings_delete_system_failed));
                        });
                    }, "delete system").start();
                })
                .show());
    }

    /**
     * Frees what Kernel.deleteSystem moved aside, in the background (some gigabytes of
     * files take a while), and says how much when it is done; `failed`, if not null, is said instead.
     */
    private void finishDeleting(String failed) {
        deleting = true;
        final android.content.Context app = getApplicationContext();
        final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        new Thread(() -> {
            long before = Setup.freeStorage(app);
            boolean gone = Kernel.finishDeleting(app);
            long freed = Math.max(0, Setup.freeStorage(app) - before);
            main.post(() -> {
                deleting = false;
                String said = failed != null ? failed
                        : gone ? app.getString(R.string.settings_delete_system_done, Setup.bytes(freed))
                        : app.getString(R.string.settings_delete_system_failed);
                android.widget.Toast.makeText(app, said, android.widget.Toast.LENGTH_LONG).show();
            });
        }, "delete system files").start();
    }

    /** A width in points, and whether at 3× it is this screen's resolution. */
    private String pointsLabel(int points) {
        return getString(Device.phoneDisplay(this, points, 3).nativeFit()
                ? R.string.phone_points_native : R.string.phone_points, points);
    }

    /** A backing scale and its pixels; at 2× iOS has no status-bar layout, so the clock is not shown. */
    private String qualityLabel(PhoneDisplay mode) {
        if (mode.quality == PhoneDisplay.AUTO)
            return getString(R.string.phone_quality_auto_resolved, mode.scale, mode.mode());
        if (!mode.storedQuality)
            return getString(R.string.phone_quality_default, mode.scale, mode.mode());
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
            labels[i] = zoom ? pointsLabel(n)
                    : qualityLabel(Device.phoneDisplay(this, current.points, n));
        }
        ui.choose(getString(zoom ? R.string.phone_zoom : R.string.phone_quality), labels, checked, which -> {
            prefs.edit().putInt(zoom ? PhoneDisplay.WIDTH : PhoneDisplay.SCALE, choices[which]).apply();
            hint = getString(R.string.phone_next_boot);
            render();
        });
    }

    // ---- Desktop on a computer ----

    private int[] currentTargetDisplayMetrics() {
        return Device.macTargetDisplayMetrics(this);
    }

    @SuppressWarnings("deprecation")
    private static String describeDisplay(Display d) {
        if (d == null) return "";
        DisplayMetrics dm = new DisplayMetrics();
        d.getRealMetrics(dm);
        String res = dm.widthPixels > 0 && dm.heightPixels > 0
                ? dm.widthPixels + "x" + dm.heightPixels
                : "";
        String name = d.getName();
        if (name != null) name = name.trim();
        if (name != null && !name.isEmpty() && !res.isEmpty()) return name + " (" + res + ")";
        if (!res.isEmpty()) return res;
        return name != null && !name.isEmpty() ? name : "External";
    }

    private String desktopSummary() {
        Display ext = MacExternalDisplay.pickDisplay(this);
        if (ext != null) return getString(R.string.mac_desktop_summary_connected, describeDisplay(ext));
        MacDesktop.Config cfg = MacDesktopPrefs.load(this);
        if (!cfg.enabled) return getString(R.string.mac_desktop_summary_off);
        int[] dm = currentTargetDisplayMetrics();
        return getString(R.string.mac_desktop_summary_on, MacDesktop.resolutionSummary(cfg, dm[0], dm[1], dm[2]));
    }

    private void macDesktop() {
        title.setText(R.string.mac_desktop_title);
        MacDesktop.Config cfg = MacDesktopPrefs.load(this);
        int[] dm = currentTargetDisplayMetrics();
        Display ext = MacExternalDisplay.pickDisplay(this);
        lastMacDisplayDesc = describeDisplay(ext);
        boolean devOn = Setup.developerOptions(this);
        boolean adbOn = MacDesktopPrefs.isUsbDebuggingEnabled(this);

        // 1. Live environment checklist
        LinearLayout envCard = group(getString(R.string.mac_desktop_status_heading));
        LinearLayout envBody = new LinearLayout(this);
        envBody.setOrientation(LinearLayout.VERTICAL);
        envBody.setPadding(dp(16), 0, dp(16), dp(16));
        envCard.addView(envBody);

        String androidFinding;
        int androidColor;
        if (Build.VERSION.SDK_INT >= 35) {
            androidFinding = getString(R.string.mac_desktop_check_android_uhid, Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
            androidColor = GREEN;
        } else if (Build.VERSION.SDK_INT >= 30) {
            androidFinding = getString(R.string.mac_desktop_check_android_mirror, Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
            androidColor = ui.warn;
        } else if (MacDesktop.Mode.supportsVirtualDisplay(Build.VERSION.SDK_INT)) {
            androidFinding = getString(R.string.mac_desktop_check_android_sdk, Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
            androidColor = ui.warn;
        } else {
            androidFinding = getString(R.string.mac_desktop_check_android_mirror_sdk, Build.VERSION.RELEASE, Build.VERSION.SDK_INT);
            androidColor = ui.warn;
        }
        ui.check(envBody, getString(R.string.mac_desktop_check_android), androidFinding, androidColor);
        ui.check(envBody, getString(R.string.mac_desktop_check_dev),
                getString(devOn ? R.string.mac_desktop_check_dev_on : R.string.mac_desktop_check_dev_off),
                devOn ? GREEN : ui.warn);
        if (!devOn) {
            cardButton(envBody, getString(R.string.phantom_open_about),
                    v -> openSettingsAction(Settings.ACTION_DEVICE_INFO_SETTINGS));
        }
        ui.check(envBody, getString(R.string.mac_desktop_check_adb),
                getString(adbOn ? R.string.mac_desktop_check_adb_on : R.string.mac_desktop_check_adb_off),
                adbOn ? GREEN : ui.warn);
        if (devOn && !adbOn) {
            cardButton(envBody, getString(R.string.phantom_open_devoptions),
                    v -> openSettingsAction(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        }
        if (ext != null) {
            ui.check(envBody, getString(R.string.mac_desktop_check_display),
                    getString(R.string.mac_desktop_check_display_found, describeDisplay(ext)), GREEN);
        } else {
            neutralCheckRow(envBody, getString(R.string.mac_desktop_check_display),
                    getString(R.string.mac_desktop_check_display_none));
        }

        // 2. Computer setup guide (scrcpy)
        if (!cfg.setupDone || showDesktopSetup) {
            LinearLayout setupCard = group(getString(R.string.mac_desktop_setup_heading));
            LinearLayout setupBody = new LinearLayout(this);
            setupBody.setOrientation(LinearLayout.VERTICAL);
            setupBody.setPadding(dp(16), dp(12), dp(16), dp(16));
            setupCard.addView(setupBody);

            ui.label(setupBody, getString(R.string.mac_desktop_setup_body), 14, WHITE);
            codeBlockWithOs(setupBody, getString(R.string.mac_desktop_setup_install_label),
                    cfg.hostOs, cfg.hostOs.installCommand(), cfg);
            if (cfg.hostOs == MacDesktop.HostOs.LINUX) {
                TextView linuxNote = ui.label(setupBody, getString(R.string.mac_desktop_setup_linux_note), 13, GREY);
                linuxNote.setPadding(0, dp(8), 0, 0);
            }
            Button releasesBtn = cardButton(setupBody, getString(R.string.mac_desktop_setup_releases),
                    v -> UpdateCheck.open(this, MacDesktop.SCRCPY_RELEASES_URL));
            LinearLayout.LayoutParams relLp = (LinearLayout.LayoutParams) releasesBtn.getLayoutParams();
            relLp.width = LinearLayout.LayoutParams.MATCH_PARENT;
            relLp.topMargin = dp(12);
            relLp.rightMargin = 0;
            releasesBtn.setLayoutParams(relLp);

            Button doneBtn = ui.button(setupBody, getString(R.string.mac_desktop_setup_done), v -> {
                cfg.setupDone = true;
                showDesktopSetup = false;
                MacDesktopPrefs.save(this, cfg);
                render();
            });
            ui.primary(doneBtn);
            LinearLayout.LayoutParams doneLp = (LinearLayout.LayoutParams) doneBtn.getLayoutParams();
            doneLp.width = LinearLayout.LayoutParams.MATCH_PARENT;
            doneLp.topMargin = dp(8);
            doneLp.rightMargin = 0;
            doneBtn.setLayoutParams(doneLp);
        } else {
            LinearLayout setupRow = group(null);
            row(setupRow, getString(R.string.mac_desktop_setup_reopen),
                    getString(R.string.mac_desktop_setup_reopen_detail), v -> {
                        showDesktopSetup = true;
                        render();
                    });
        }

        // 3. Launch command & Start button
        LinearLayout launchCard = group(getString(R.string.mac_desktop_launch_heading));
        LinearLayout launchBody = new LinearLayout(this);
        launchBody.setOrientation(LinearLayout.VERTICAL);
        launchBody.setPadding(dp(16), dp(12), dp(16), dp(16));
        launchCard.addView(launchBody);

        if (cfg.mode.usesScrcpy()) {
            String cmd = MacDesktop.buildCommand(cfg, dm[0], dm[1], dm[2], Build.VERSION.SDK_INT);
            codeBlockWithOs(launchBody, getString(R.string.mac_desktop_launch_cmd_label),
                    cfg.hostOs, cmd, cfg);
            TextView tip = ui.label(launchBody,
                    getString(cfg.hostOs == MacDesktop.HostOs.MACOS
                            ? R.string.mac_desktop_launch_tip_macos : R.string.mac_desktop_launch_tip_pc),
                    13, GREY);
            tip.setPadding(0, dp(10), 0, 0);
        } else {
            ui.label(launchBody, getString(R.string.mac_desktop_launch_external_note), 14, GREY);
        }
        Button startBtn = ui.button(launchBody,
                getString(restartingMac ? R.string.mac_desktop_restarting : R.string.mac_desktop_start),
                v -> startMacDesktop(cfg));
        startBtn.setEnabled(!restartingMac);
        ui.primary(startBtn);
        LinearLayout.LayoutParams startLp = (LinearLayout.LayoutParams) startBtn.getLayoutParams();
        startLp.width = LinearLayout.LayoutParams.MATCH_PARENT;
        startLp.topMargin = dp(14);
        startLp.rightMargin = 0;
        startBtn.setLayoutParams(startLp);

        // 4. Display & input options
        LinearLayout opts = group(getString(R.string.mac_desktop_options_heading));
        ui.switchRow(opts, getString(R.string.mac_desktop_enable),
                getString(cfg.enabled ? R.string.mac_desktop_enable_on : R.string.mac_desktop_enable_off),
                cfg.enabled, (button, checked) -> {
                    cfg.enabled = checked;
                    MacDesktopPrefs.save(this, cfg);
                    button.post(this::render);
                });
        row(opts, getString(R.string.mac_desktop_resolution),
                presetDetail(cfg, dm[0], dm[1], dm[2]), v -> chooseDesktopPreset(cfg));
        row(opts, getString(R.string.mac_desktop_mode),
                modeLabel(cfg.mode), v -> chooseDesktopMode(cfg));
        boolean swapAltCmd = MacDesktopPrefs.swapAltCmd(this);
        ui.switchRow(opts, getString(R.string.mac_desktop_swap_alt_cmd),
                getString(swapAltCmd ? R.string.mac_desktop_swap_alt_cmd_on : R.string.mac_desktop_swap_alt_cmd_off),
                swapAltCmd, (button, checked) -> {
                    MacDesktopPrefs.setSwapAltCmd(this, checked);
                    button.post(this::render);
                });
        ui.switchRow(opts, getString(R.string.mac_desktop_natural_scroll),
                getString(cfg.naturalScroll ? R.string.mac_desktop_natural_scroll_on : R.string.mac_desktop_natural_scroll_off),
                cfg.naturalScroll, (button, checked) -> {
                    cfg.naturalScroll = checked;
                    MacDesktopPrefs.save(this, cfg);
                    button.post(this::render);
                });
        ui.switchRow(opts, getString(R.string.mac_desktop_hide_overlay),
                getString(cfg.hideOverlay ? R.string.mac_desktop_hide_overlay_on : R.string.mac_desktop_hide_overlay_off),
                cfg.hideOverlay, (button, checked) -> {
                    cfg.hideOverlay = checked;
                    MacDesktopPrefs.save(this, cfg);
                    button.post(this::render);
                });
        if (cfg.mode.usesScrcpy() && MacDesktop.Mode.supportsAudioForward(Build.VERSION.SDK_INT)) {
            ui.switchRow(opts, getString(R.string.mac_desktop_forward_audio),
                    getString(cfg.forwardAudio ? R.string.mac_desktop_forward_audio_on : R.string.mac_desktop_forward_audio_off),
                    cfg.forwardAudio, (button, checked) -> {
                        cfg.forwardAudio = checked;
                        MacDesktopPrefs.save(this, cfg);
                        button.post(this::render);
                    });
        }
        if (cfg.mode.usesMirror()) {
            ui.switchRow(opts, getString(R.string.mac_desktop_turn_screen_off),
                    getString(cfg.turnScreenOff ? R.string.mac_desktop_turn_screen_off_on : R.string.mac_desktop_turn_screen_off_off),
                    cfg.turnScreenOff, (button, checked) -> {
                        cfg.turnScreenOff = checked;
                        MacDesktopPrefs.save(this, cfg);
                        button.post(this::render);
                    });
        }
        ui.footer(opts, getString(R.string.mac_desktop_footer));
    }

    /** Secondary button placed inside a card (#1C1C1E): use black background so it stands out. */
    private Button cardButton(LinearLayout parent, String label, View.OnClickListener click) {
        Button b = ui.button(parent, label, click);
        b.setBackgroundTintList(ColorStateList.valueOf(ui.bg));
        return b;
    }

    /** Neutral bullet row matching ui.check() alignment without showing a warning '!' mark. */
    private void neutralCheckRow(LinearLayout parent, String heading, String detail) {
        LinearLayout row = new LinearLayout(this);
        TextView mark = new TextView(this);
        mark.setText("\u2022");
        mark.setTextColor(GREY);
        mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        mark.setTypeface(Typeface.DEFAULT_BOLD);
        mark.setMinWidth(dp(28));
        row.addView(mark);
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView l = new TextView(this);
        l.setText(heading);
        l.setTextColor(WHITE);
        l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        l.setTypeface(Typeface.DEFAULT_BOLD);
        words.addView(l);
        TextView f = new TextView(this);
        f.setText(detail);
        f.setTextColor(GREY);
        f.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        words.addView(f);
        row.addView(words, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        parent.addView(row, ui.wrap(dp(16)));
    }

    /**
     * Renders a dark code block with an OS switcher (macOS | Windows | Linux) pinned to its
     * top-right corner, plus Copy and Share actions below.
     */
    private void codeBlockWithOs(LinearLayout parent, String headerLabel, MacDesktop.HostOs selected,
                                 String command, MacDesktop.Config cfg) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable boxBg = new GradientDrawable();
        boxBg.setColor(ui.bg);
        boxBg.setCornerRadius(dp(10));
        boxBg.setStroke(dp(1), ui.line);
        box.setBackground(boxBg);
        box.setPadding(dp(12), dp(10), dp(12), dp(10));
        parent.addView(box, ui.wrap(dp(10)));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView headTitle = ui.label(header, headerLabel, 12, GREY);
        headTitle.setSingleLine(true);
        headTitle.setEllipsize(TextUtils.TruncateAt.END);
        headTitle.setPadding(0, 0, dp(8), 0);
        headTitle.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout osTabs = new LinearLayout(this);
        osTabs.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable tabsBg = new GradientDrawable();
        tabsBg.setColor(ui.card);
        tabsBg.setCornerRadius(dp(8));
        osTabs.setBackground(tabsBg);
        osTabs.setPadding(dp(2), dp(2), dp(2), dp(2));

        for (MacDesktop.HostOs os : MacDesktop.HostOs.values()) {
            boolean active = os == selected;
            TextView pill = new TextView(this);
            pill.setText(os.label);
            pill.setSingleLine(true);
            pill.setTextSize(11);
            pill.setTypeface(active ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            pill.setTextColor(active ? Color.BLACK : GREY);
            pill.setPadding(dp(7), dp(4), dp(7), dp(4));
            if (active) {
                GradientDrawable pillBg = new GradientDrawable();
                pillBg.setColor(ui.accent);
                pillBg.setCornerRadius(dp(6));
                pill.setBackground(pillBg);
            }
            pill.setOnClickListener(v -> {
                if (cfg.hostOs != os) {
                    cfg.hostOs = os;
                    MacDesktopPrefs.save(this, cfg);
                    render();
                }
            });
            osTabs.addView(pill);
        }
        header.addView(osTabs);
        box.addView(header, ui.wrap(0));

        TextView codeView = ui.label(box, command, 12, WHITE);
        codeView.setTypeface(Typeface.MONOSPACE);
        codeView.setTextIsSelectable(true);
        codeView.setPadding(0, dp(10), 0, dp(6));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button copyBtn = ui.button(actions, getString(R.string.mac_desktop_copy), null);
        copyBtn.setOnClickListener(v -> {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("scrcpy", command));
            copyBtn.setText(R.string.mac_desktop_copied);
        });
        ui.button(actions, getString(R.string.mac_desktop_share), v -> {
            try {
                Intent share = new Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, command);
                startActivity(Intent.createChooser(share, getString(R.string.mac_desktop_share_title)));
            } catch (ActivityNotFoundException ignored) { }
        });
        box.addView(actions);
    }

    private String presetDetail(MacDesktop.Config cfg, int dispW, int dispH, int dispDpi) {
        if (cfg.preset == MacDesktop.Preset.AUTO) {
            return getString(R.string.mac_desktop_resolution_auto_detail,
                    MacDesktop.resolutionSummary(cfg, dispW, dispH, dispDpi));
        }
        if (cfg.preset == MacDesktop.Preset.CUSTOM) {
            return getString(R.string.mac_desktop_resolution_custom_detail,
                    MacDesktop.resolutionSummary(cfg, dispW, dispH, dispDpi));
        }
        return cfg.preset.label;
    }

    private String modeLabel(MacDesktop.Mode mode) {
        switch (mode) {
            case VIRTUAL_UHID: return getString(R.string.mac_desktop_mode_virtual_uhid);
            case MIRROR_UHID: return getString(R.string.mac_desktop_mode_mirror_uhid);
            case VIRTUAL_SDK: return getString(R.string.mac_desktop_mode_virtual_sdk);
            case MIRROR_SDK: return getString(R.string.mac_desktop_mode_mirror_sdk);
            case EXTERNAL_DISPLAY: return getString(R.string.mac_desktop_mode_external);
            default: return mode.name();
        }
    }

    private String modeDetail(MacDesktop.Mode mode) {
        switch (mode) {
            case VIRTUAL_UHID: return getString(R.string.mac_desktop_mode_virtual_uhid_desc);
            case MIRROR_UHID: return getString(R.string.mac_desktop_mode_mirror_uhid_desc);
            case VIRTUAL_SDK: return getString(R.string.mac_desktop_mode_virtual_sdk_desc);
            case MIRROR_SDK: return getString(R.string.mac_desktop_mode_mirror_sdk_desc);
            case EXTERNAL_DISPLAY: return getString(R.string.mac_desktop_mode_external_desc);
            default: return "";
        }
    }

    private void chooseDesktopPreset(MacDesktop.Config cfg) {
        MacDesktop.Preset[] presets = MacDesktop.Preset.values();
        String[] labels = new String[presets.length];
        int[] dm = currentTargetDisplayMetrics();
        for (int i = 0; i < presets.length; i++) {
            if (presets[i] == MacDesktop.Preset.AUTO) {
                MacDesktop.Config autoCfg = new MacDesktop.Config();
                autoCfg.preset = MacDesktop.Preset.AUTO;
                labels[i] = getString(R.string.mac_desktop_resolution_auto_detail,
                        MacDesktop.resolutionSummary(autoCfg, dm[0], dm[1], dm[2]));
            } else if (presets[i] == MacDesktop.Preset.CUSTOM) {
                labels[i] = getString(R.string.mac_desktop_resolution_custom_detail,
                        cfg.customWidth + "\u00d7" + cfg.customHeight);
            } else {
                labels[i] = presets[i].label;
            }
        }
        ui.choose(getString(R.string.mac_desktop_resolution), labels, cfg.preset.ordinal(), which -> {
            MacDesktop.Preset picked = presets[which];
            if (picked == MacDesktop.Preset.CUSTOM) {
                promptCustomResolution(cfg);
            } else {
                cfg.preset = picked;
                MacDesktopPrefs.save(this, cfg);
                render();
            }
        });
    }

    private void promptCustomResolution(MacDesktop.Config cfg) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(24), dp(8), dp(24), dp(4));

        TextView note = new TextView(this);
        note.setText(R.string.mac_desktop_custom_hint);
        note.setTextColor(GREY);
        note.setTextSize(13);
        form.addView(note);

        int fieldPad = dp(14);
        EditText widthInput = new EditText(this);
        widthInput.setHint(R.string.mac_desktop_custom_width);
        widthInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        widthInput.setTextColor(WHITE);
        widthInput.setHintTextColor(GREY);
        widthInput.setText(String.valueOf(cfg.customWidth));
        widthInput.setBackgroundResource(R.drawable.dialog_input_bg);
        widthInput.setPadding(fieldPad, dp(12), fieldPad, dp(12));
        form.addView(widthInput, ui.wrap(dp(12)));

        EditText heightInput = new EditText(this);
        heightInput.setHint(R.string.mac_desktop_custom_height);
        heightInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        heightInput.setTextColor(WHITE);
        heightInput.setHintTextColor(GREY);
        heightInput.setText(String.valueOf(cfg.customHeight));
        heightInput.setBackgroundResource(R.drawable.dialog_input_bg);
        heightInput.setPadding(fieldPad, dp(12), fieldPad, dp(12));
        form.addView(heightInput, ui.wrap(dp(8)));

        Dialogs.builder(this)
                .setTitle(R.string.mac_desktop_custom_title)
                .setView(form)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    int parsedW = cfg.customWidth;
                    int parsedH = cfg.customHeight;
                    try { parsedW = Integer.parseInt(widthInput.getText().toString().trim()); }
                    catch (NumberFormatException ignored) { }
                    try { parsedH = Integer.parseInt(heightInput.getText().toString().trim()); }
                    catch (NumberFormatException ignored) { }
                    cfg.preset = MacDesktop.Preset.CUSTOM;
                    cfg.customWidth = MacDesktop.clampWidth(Math.max(parsedW, parsedH));
                    cfg.customHeight = MacDesktop.clampHeight(Math.min(parsedW, parsedH));
                    MacDesktopPrefs.save(this, cfg);
                    render();
                })
                .show();
    }

    private void chooseDesktopMode(MacDesktop.Config cfg) {
        MacDesktop.Mode[] modes = MacDesktop.Mode.supportedModesForApi(Build.VERSION.SDK_INT);
        String[] labels = new String[modes.length];
        int checked = 0;
        for (int i = 0; i < modes.length; i++) {
            if (modes[i] == cfg.mode) checked = i;
            labels[i] = modeLabel(modes[i]) + " — " + modeDetail(modes[i]);
        }
        ui.choose(getString(R.string.mac_desktop_mode), labels, checked, which -> {
            cfg.mode = modes[which];
            MacDesktopPrefs.save(this, cfg);
            render();
        });
    }

    private void startMacDesktop(MacDesktop.Config cfg) {
        if (restartingMac) return;
        cfg.enabled = true;
        MacDesktopPrefs.save(this, cfg);
        final String desiredSpec = MacDesktop.panelSpec(Device.macPanelGeometry(this));
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            final String runningSpec = Kernel.probeRunningMacPanelSpec(app);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (runningSpec == null || runningSpec.equals(desiredSpec)) {
                    openMainActivity();
                    return;
                }
                String body = runningSpec.isEmpty()
                        ? getString(R.string.mac_desktop_restart_body_unknown, desiredSpec)
                        : getString(R.string.mac_desktop_restart_body, runningSpec);
                Dialogs.danger(Dialogs.builder(this)
                        .setTitle(getString(R.string.mac_desktop_restart_title, desiredSpec))
                        .setMessage(body)
                        .setNegativeButton(R.string.mac_desktop_open_without_restart, (d, w) -> openMainActivity())
                        .setPositiveButton(R.string.mac_desktop_restart_now, (d, w) -> {
                            if (restartingMac) return;
                            restartingMac = true;
                            render();
                            new Thread(() -> {
                                Kernel.restartMac(app);
                                runOnUiThread(() -> {
                                    restartingMac = false;
                                    if (!isFinishing() && !isDestroyed()) reopenMainActivityAfterRestart();
                                });
                            }, "restart-mac").start();
                        })
                        .show());
            });
        }, "probe-mac").start();
    }

    private boolean startingSafe;

    private void safeStart() {
        if (startingSafe || deleting) return;
        if (DownloadService.running()) {
            android.widget.Toast.makeText(this, R.string.settings_device_busy, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (Installer.busy()) {
            android.widget.Toast.makeText(this, R.string.settings_delete_system_installing, android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        if (Setup.needed(this)) {
            startActivity(new Intent(this, SetupActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            finish();
            return;
        }
        new AlertDialog.Builder(this).setTitle(R.string.safe_start).setMessage(R.string.safe_detail)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    if (startingSafe || deleting) return;
                    startingSafe = true;
                    final android.content.Context app = getApplicationContext();
                    new Thread(() -> {
                        String failure = null;
                        try {
                            if (Kernel.safeBoot(app) != Kernel.State.RUNNING)
                                failure = getString(R.string.safe_failed);
                        } catch (java.io.IOException | RuntimeException e) {
                            failure = getString(R.string.safe_failed) + " " + e.getMessage();
                        }
                        String error = failure;
                        runOnUiThread(() -> {
                            startingSafe = false;
                            if (isDestroyed() || isFinishing()) return;
                            if (error == null) reopenMainActivityAfterRestart();
                            else android.widget.Toast.makeText(this, error, android.widget.Toast.LENGTH_LONG).show();
                        });
                    }, "safe boot").start();
                }).show();
    }

    private void openMainActivity() {
        startActivity(new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    private void reopenMainActivityAfterRestart() {
        startActivity(new Intent(this, MainActivity.class)
                .setAction(MainActivity.ACTION_MAC_RESTARTED)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
    }

    private boolean lanAllowed() {
        return checkSelfPermission(LAN) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private int lanSummary() {
        return lanAllowed() ? R.string.net_lan_on : R.string.net_lan_off;
    }

    private void manageLan() {
        if (!lanAllowed() && (shouldShowRequestPermissionRationale(LAN)
                || !getSharedPreferences("panel", MODE_PRIVATE).getBoolean("lanAsked", false))) {
            requestPermissions(new String[]{LAN}, REQUEST_LAN);
            return;
        }
        appPermissions();
    }

    private int locationSummary() {
        return LocationLink.granted(this) ? R.string.location_allowed : R.string.location_denied;
    }

    // Users can revoke access here, or enable it after Android stops prompting.
    private void appPermissions() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", getPackageName(), null)));
        } catch (ActivityNotFoundException e) {
            openSettingsAction(Settings.ACTION_SETTINGS);
        }
    }

    private void openSettingsAction(String action) {
        try {
            startActivity(new Intent(action));
        } catch (ActivityNotFoundException e) {
            android.widget.Toast.makeText(this, action, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void about() {
        title.setText(R.string.settings_cat_about);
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

        LinearLayout g = group(null);
        updateDetail = row(g, getString(R.string.settings_update), getString(R.string.settings_version, version()), v -> checkUpdate());
        if (checking) updateDetail.setText(R.string.update_checking);
        ui.switchRow(g, getString(R.string.settings_beta), getString(R.string.settings_beta_detail), UpdateCheck.beta(this),
                (button, checked) -> {
                    UpdateCheck.setBeta(this, checked);
                    if (checked) button.post(this::checkUpdate);  // what turning it on is for
                });
        ui.footer(g, getString(R.string.settings_beta_note));
        paragraph(getString(R.string.about_body));
        g = group(null);
        row(g, getString(R.string.about_site), "idroid.run", v -> UpdateCheck.open(this, SITE));
        row(g, getString(R.string.about_source), "github.com/" + UpdateCheck.REPO, v -> UpdateCheck.open(this, SOURCE));
        row(g, getString(R.string.about_releases), null, v -> UpdateCheck.open(this, SOURCE + "/releases"));
        row(g, getString(R.string.settings_licenses), null, v -> go(Page.LICENSES));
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
        AlertDialog dialog = Dialogs.builder(this).setTitle(R.string.crashes_title)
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

    private void previewLogs() {
        if (collecting) return;
        collecting = true;
        android.content.Context app = getApplicationContext();
        new Thread(() -> {
            String text = LogShare.excerpt(app);
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                android.widget.EditText editor = new android.widget.EditText(this);
                editor.setMaxLines(10);
                editor.setTextSize(13);
                editor.setSaveEnabled(false);
                editor.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                        | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                editor.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(40000)});
                editor.setText(text);
                Dialogs.builder(this).setTitle(R.string.logs_text).setMessage(R.string.logs_text_detail)
                        .setView(editor).setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(R.string.exit_share, (d, w) ->
                                LogShare.shareSummary(this, editor.getText().toString())).show();
            });
        }, "log-preview").start();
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
                if (z == null) Toast.makeText(this, getString(R.string.logs_failed, err), Toast.LENGTH_LONG).show();
                render();  // refresh the last-collection-error row either way
                if (z != null) LogShare.share(this, z);
            });
        }, "logs").start();
    }

    /** The persisted summary on the clipboard; no ZIP or share sheet involved. */
    private void copySummary() {
        if (collecting) return;
        collecting = true;
        B1Session.ShareRequest benchmark;
        try { benchmark = B1Session.requestShare(); }
        catch (RuntimeException | LinkageError ignored) { benchmark = null; }
        final B1Session.ShareRequest request = benchmark;
        final android.content.Context app = getApplicationContext();
        Toast.makeText(this, R.string.logs_collecting_summary, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String summary = null, error = null;
            try { summary = LogShare.captureSummary(app, request); }
            catch (RuntimeException e) { error = String.valueOf(e.getMessage()); }
            final String text = summary, err = error;
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                if (text == null) {
                    DiagnosticsStore.recordError(Kernel.home(app), "copy_summary", err);
                    Toast.makeText(this, getString(R.string.logs_failed, err), Toast.LENGTH_LONG).show();
                    render();
                    return;
                }
                ClipboardManager cm = getSystemService(ClipboardManager.class);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("A droid performance summary", text));
                    Toast.makeText(this, R.string.logs_summary_copied, Toast.LENGTH_SHORT).show();
                }
            });
        }, "copy-summary").start();
    }

    /** Report text to a document the user picks; nothing is written to public storage before that. */
    private void saveReport() {
        if (collecting) return;
        collecting = true;
        B1Session.ShareRequest benchmark;
        try { benchmark = B1Session.requestShare(); }
        catch (RuntimeException | LinkageError ignored) { benchmark = null; }
        final B1Session.ShareRequest request = benchmark;
        final android.content.Context app = getApplicationContext();
        Toast.makeText(this, R.string.logs_collecting_summary, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            java.io.File pending = null;
            String error = null;
            try {
                String report = LogShare.reportText(app, request);
                java.io.File dir = LogProvider.dir(app);
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no " + dir);
                pending = new java.io.File(dir, "adroid-diagnostic-report.txt");
                java.nio.file.Files.write(pending.toPath(), report.getBytes(StandardCharsets.UTF_8));
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final java.io.File file = pending;
            final String err = error;
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                if (file == null) {
                    DiagnosticsStore.recordError(Kernel.home(app), "save_report", err);
                    Toast.makeText(this, getString(R.string.logs_failed, err), Toast.LENGTH_LONG).show();
                    render();
                    return;
                }
                launchSaveDocument(REQ_SAVE_REPORT, "text/plain", file);
            });
        }, "save-report").start();
    }

    /** The logs ZIP to a document the user picks, instead of the share sheet. */
    private void saveLogs() {
        if (collecting) return;
        collecting = true;
        B1Session.ShareRequest benchmark;
        try { benchmark = B1Session.requestShare(); }
        catch (RuntimeException | LinkageError ignored) { benchmark = null; }
        final B1Session.ShareRequest request = benchmark;
        final android.content.Context app = getApplicationContext();
        if (logsDetail != null) {
            logsDetail.setText(R.string.logs_collecting);
            logsDetail.setTextColor(GREY);
        }
        new Thread(() -> {
            java.io.File zip = null;
            String error = null;
            try { zip = LogShare.collect(app, request); }
            catch (IOException | RuntimeException e) { error = String.valueOf(e.getMessage()); }
            final java.io.File file = zip;
            final String err = error;
            runOnUiThread(() -> {
                collecting = false;
                if (isFinishing() || isDestroyed()) return;
                if (file == null) {
                    Toast.makeText(this, getString(R.string.logs_failed, err), Toast.LENGTH_LONG).show();
                    render();
                    return;
                }
                launchSaveDocument(REQ_SAVE_LOGS, "application/zip", file);
            });
        }, "save-logs").start();
    }

    private void launchSaveDocument(int requestCode, String type, java.io.File pending) {
        pendingSaveName = pending.getName();
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(type)
                .putExtra(Intent.EXTRA_TITLE, pending.getName());
        try {
            startActivityForResult(intent, requestCode);
        } catch (ActivityNotFoundException e) {
            DiagnosticsStore.recordError(Kernel.home(this), "save_document",
                    String.valueOf(e.getMessage()));
            Toast.makeText(this, getString(R.string.logs_save_failed, e.getMessage()),
                    Toast.LENGTH_LONG).show();
            render();
        }
    }

    private void writePendingSave(Uri uri, String stage) {
        final String name = pendingSaveName;
        pendingSaveName = null;
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            String error = null;
            try {
                if (name == null) throw new IOException("no pending file");
                java.io.File pending = new java.io.File(LogProvider.dir(app), name);
                try (java.io.InputStream in = new java.io.FileInputStream(pending);
                     java.io.OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new IOException("cannot open the chosen document");
                    byte[] buf = new byte[64 << 10];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                }
            } catch (IOException | RuntimeException e) {
                error = String.valueOf(e.getMessage());
            }
            final String err = error;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (err == null) {
                    DiagnosticsStore.clearError(Kernel.home(app));
                    Toast.makeText(this, R.string.logs_saved, Toast.LENGTH_SHORT).show();
                } else {
                    DiagnosticsStore.recordError(Kernel.home(app), stage, err);
                    Toast.makeText(this, getString(R.string.logs_save_failed, err), Toast.LENGTH_LONG).show();
                }
                render();
            });
        }, "write-save").start();
    }

    private void showLastError() {
        String error = DiagnosticsStore.readError(Kernel.home(this));
        new AlertDialog.Builder(this).setTitle(R.string.settings_last_error)
                .setMessage(error == null ? getString(R.string.settings_last_error_none) : error)
                .setPositiveButton(android.R.string.ok, null).show();
    }

    /**
     * GitHub's chooser of what to open: the bug form (ISSUE_TEMPLATE/bug.yml), or Discussions
     * for a question or an idea. Not issues/new with a text, which opens a blank issue past the
     * form. The device's facts reach the report in the logs' device.txt.
     */
    private void feedback() {
        String soc = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : Build.HARDWARE;
        String phone = Build.MANUFACTURER + " " + Build.MODEL + ", " + soc
                + ", Android " + Build.VERSION.RELEASE;
        String version = version();
        // Show exactly what goes in the URL before leaving the app. Keep the chooser
        // for questions, ideas and reports without device details.
        String[] choices = {getString(R.string.feedback_prefill) + "\n" + version + " · " + phone,
                getString(R.string.feedback_chooser)};
        Dialogs.builder(this).setTitle(R.string.settings_feedback)
                .setItems(choices, (dialog, which) -> {
                    // Use the field ids in bug.yml. A body parameter bypasses the required form.
                    String url = which == 0 ? android.net.Uri.parse(SOURCE + "/issues/new").buildUpon()
                            .appendQueryParameter("template", "bug.yml")
                            .appendQueryParameter("version", version)
                            .appendQueryParameter("device", phone).build().toString()
                            : SOURCE + "/issues/new/choose";
                    UpdateCheck.open(this, url);
                }).setNegativeButton(android.R.string.cancel, null).show();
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
                new String[] {"gpu-host", "gpu-probe", "ikernel", "renderer", "renderer-probe", "probe-parent",
                        "summary", "previous", "last-error", "profile.json", "calibration"},
                new String[] {"gpu-host.log", "gpu-probe.log", "ikernel.log", B1Renderer.RUNTIME, B1Renderer.PROBE,
                        B1Probe.PARENT_ENTRY, DiagnosticsStore.DIR + "/" + DiagnosticsStore.LATEST,
                        DiagnosticsStore.DIR + "/" + DiagnosticsStore.PREVIOUS,
                        DiagnosticsStore.DIR + "/" + DiagnosticsStore.LAST_ERROR,
                        "device-profile.json", "calibration-override.json"},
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
                cm.setPrimaryClip(ClipData.newPlainText("A droid Diagnostics", report));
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
        AndroidFolder.picked(this, requestCode, resultCode, data);
        if (requestCode == REQ_SAVE_REPORT || requestCode == REQ_SAVE_LOGS) {
            // Cancelled picker: the summary stays persisted and the pending file stays in
            // cache; nothing was written anywhere public.
            if (resultCode == RESULT_OK && data != null && data.getData() != null)
                writePendingSave(data.getData(), requestCode == REQ_SAVE_LOGS ? "save_logs" : "save_report");
            return;
        }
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
