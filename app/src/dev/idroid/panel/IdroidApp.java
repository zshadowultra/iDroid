// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.res.Resources;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Process entry point that captures uncaught Java exceptions, persists a diagnostic report to
 * app-private storage, and opens {@link CrashReportActivity} in an isolated {@code :crash}
 * process so the user can copy or share the stack trace on device. Also gives the
 * application context the language chosen in Settings (AppLanguage), looked up on
 * each getResources() call so a new choice applies without restarting the process, and
 * starts the optional privilege backend listener without blocking startup.
 */
public final class IdroidApp extends Application {
    static final String CRASH_FILE = "last-crash.txt";
    private static final String CRASH_PREFS = "crash";
    private static final String KEY_LAST_CRASH_MS = "last-crash-ms";
    private static final long LOOP_GUARD_MS = 3000L;
    private static final int MAX_INTENT_CHARS = 180_000;

    private final AtomicBoolean handlingCrash = new AtomicBoolean(false);

    @Override
    public void onCreate() {
        long observedUs = System.nanoTime() / 1000;
        super.onCreate();
        if (isCrashProcess()) return;
        B1Session.appObserved(observedUs);
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) ->
                handleUncaught(thread, throwable, previous));
        HostPrivilege.init(this);
    }

    private boolean isCrashProcess() {
        if (Build.VERSION.SDK_INT >= 28) {
            String name = Application.getProcessName();
            if (name != null && name.endsWith(":crash")) return true;
        }
        return false;
    }

    private void handleUncaught(Thread thread, Throwable throwable,
                                Thread.UncaughtExceptionHandler previous) {
        if (!handlingCrash.compareAndSet(false, true)) {
            if (previous != null) previous.uncaughtException(thread, throwable);
            return;
        }
        String report = buildReport(thread, throwable);
        writeReportFile(report);
        Log.e("iDroidCrash", report);

        long now = System.currentTimeMillis();
        boolean recentLoop = false;
        try {
            SharedPreferences prefs = getSharedPreferences(CRASH_PREFS, MODE_PRIVATE);
            long last = prefs.getLong(KEY_LAST_CRASH_MS, 0L);
            recentLoop = last > 0L && (now - last) < LOOP_GUARD_MS;
            prefs.edit().putLong(KEY_LAST_CRASH_MS, now).commit();
        } catch (Throwable ignored) { }

        if (!recentLoop) {
            try {
                String intentReport = report.length() > MAX_INTENT_CHARS
                        ? report.substring(0, MAX_INTENT_CHARS) + "\n…(truncated; see files/" + CRASH_FILE + ")"
                        : report;
                Intent launch = new Intent(this, CrashReportActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                | Intent.FLAG_ACTIVITY_CLEAR_TASK
                                | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        .putExtra(CrashReportActivity.EXTRA_REPORT, intentReport);
                startActivity(launch);
                Process.killProcess(Process.myPid());
                System.exit(10);
                return;
            } catch (Throwable t) {
                Log.e("iDroidCrash", "Failed to launch CrashReportActivity", t);
            }
        }

        if (previous != null) {
            previous.uncaughtException(thread, throwable);
        } else {
            Process.killProcess(Process.myPid());
            System.exit(10);
        }
    }

    @SuppressWarnings("deprecation")
    private String buildReport(Thread thread, Throwable throwable) {
        StringBuilder sb = new StringBuilder(2048);
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        sb.append("=== A droid Crash Report ===\n");
        sb.append("Time (UTC): ").append(fmt.format(new Date())).append('\n');
        sb.append("Package: ").append(getPackageName()).append('\n');
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            long code = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            sb.append("App Version: ").append(pi.versionName).append(" (").append(code).append(")\n");
        } catch (Throwable ignored) { }
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.BRAND).append(' ').append(Build.MODEL)
                .append(" (").append(Build.DEVICE).append(" / ").append(Build.HARDWARE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) {
            sb.append("SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        }
        sb.append("Android: ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABIs: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
        sb.append("Fingerprint: ").append(Build.FINGERPRINT).append('\n');
        if (thread != null) {
            sb.append("Thread: ").append(thread.getName())
                    .append(" (id=").append(thread.getId()).append(")\n");
        }
        sb.append('\n');
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        if (throwable != null) {
            throwable.printStackTrace(pw);
        } else {
            pw.println("(no throwable)");
        }
        pw.flush();
        sb.append(sw.toString());
        return sb.toString();
    }

    private void writeReportFile(String report) {
        try {
            File out = new File(getFilesDir(), CRASH_FILE);
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(report.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
        } catch (IOException ignored) { }
    }

    private volatile String localizedTag = "";
    private volatile Context localized;


    @Override
    public Resources getResources() {
        String tag = AppLanguage.saved(this);
        if (tag.isEmpty()) return super.getResources();
        Context c = localized;
        if (c == null || !tag.equals(localizedTag)) {
            synchronized (this) {
                if (localized == null || !tag.equals(localizedTag)) {
                    localized = AppLanguage.wrap(getBaseContext(), tag);
                    localizedTag = tag;
                }
                c = localized;
            }
        }
        return c.getResources();
    }
}
