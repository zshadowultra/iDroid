// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Isolated crash report viewer ({@code :crash} process) shown when an uncaught exception occurs
 * in the main app process. Lets the user inspect, copy, or share the full stack trace and
 * restart the app cleanly.
 */
public final class CrashReportActivity extends Activity {
    static final String EXTRA_REPORT = "report";

    private String reportText;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        reportText = loadReport();

        int bg = safeColor(R.color.bg, 0xFF000000);
        int card = safeColor(R.color.card, 0xFF1C1C1E);
        int textPrimary = safeColor(R.color.text_primary, 0xFFF5F5F7);
        int textSecondary = safeColor(R.color.text_secondary, 0xFF8E8E93);
        int accent = safeColor(R.color.accent, 0xFF3DDC84);
        int errorColor = safeColor(R.color.error, 0xFFFF453A);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(bg);
        root.setFitsSystemWindows(true);
        int pad = dp(20);
        root.setPadding(pad, dp(24), pad, dp(16));

        TextView badge = new TextView(this);
        badge.setText(R.string.crash_badge);
        badge.setTextColor(errorColor);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setAllCaps(true);
        root.addView(badge);

        TextView title = new TextView(this);
        title.setText(R.string.crash_title);
        title.setTextColor(textPrimary);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, dp(4), 0, dp(6));
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText(R.string.crash_subtitle);
        subtitle.setTextColor(textSecondary);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        subtitle.setPadding(0, 0, 0, dp(14));
        root.addView(subtitle);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        actions.setPadding(0, 0, 0, dp(12));

        Button copyBtn = makeButton(R.string.crash_copy, accent, Color.BLACK);
        copyBtn.setOnClickListener(v -> copyReport());
        actions.addView(copyBtn, buttonParams(true, dp(8)));

        Button shareBtn = makeButton(R.string.crash_share, card, accent);
        shareBtn.setOnClickListener(v -> shareReport());
        actions.addView(shareBtn, buttonParams(false, dp(8)));

        Button restartBtn = makeButton(R.string.crash_restart, card, textPrimary);
        restartBtn.setOnClickListener(v -> restartApp());
        actions.addView(restartBtn, buttonParams(false, 0));

        root.addView(actions, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(card);
        cardBg.setCornerRadius(dp(12));
        scroll.setBackground(cardBg);

        TextView logView = new TextView(this);
        logView.setText(reportText);
        logView.setTextColor(textPrimary);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        logView.setPadding(dp(14), dp(14), dp(14), dp(14));
        scroll.addView(logView);

        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(scroll, scrollLp);

        setContentView(root);
    }

    private Button makeButton(int labelRes, int bgColor, int fgColor) {
        Button b = new Button(this);
        b.setText(labelRes);
        b.setAllCaps(false);
        b.setMinHeight(dp(48));
        b.setBackgroundTintList(ColorStateList.valueOf(bgColor));
        b.setTextColor(fgColor);
        return b;
    }

    private LinearLayout.LayoutParams buttonParams(boolean grow, int rightMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                grow ? 0 : LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                grow ? 1f : 0f);
        lp.rightMargin = rightMargin;
        return lp;
    }

    private void copyReport() {
        try {
            ClipboardManager cm = getSystemService(ClipboardManager.class);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("A droid crash log", reportText));
                Toast.makeText(this, R.string.crash_copied, Toast.LENGTH_SHORT).show();
            }
        } catch (RuntimeException e) {
            Toast.makeText(this, e.getMessage() != null ? e.getMessage() : "Copy failed", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareReport() {
        try {
            Intent send = new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.crash_title))
                    .putExtra(Intent.EXTRA_TEXT, reportText);
            startActivity(Intent.createChooser(send, getString(R.string.crash_share)));
        } catch (RuntimeException ignored) { }
    }

    private void restartApp() {
        try {
            Intent launch = new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            startActivity(launch);
        } catch (RuntimeException ignored) { }
        finish();
    }

    private String loadReport() {
        Intent intent = getIntent();
        if (intent != null) {
            String extra = intent.getStringExtra(EXTRA_REPORT);
            if (extra != null && !extra.trim().isEmpty()) return extra;
        }
        File file = new File(getFilesDir(), IdroidApp.CRASH_FILE);
        if (file.isFile()) {
            try (FileInputStream in = new FileInputStream(file)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                String text = out.toString(StandardCharsets.UTF_8.name());
                if (!text.trim().isEmpty()) return text;
            } catch (IOException ignored) { }
        }
        return getString(R.string.crash_empty);
    }

    private int safeColor(int resId, int fallback) {
        try {
            return getColor(resId);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
