package dev.idroid.panel;

import android.app.Activity;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The iPhone that runs on this device: boots it (Kernel) and shows its screen, on the whole
 * of this one's, with its sound. The Android volume keys are the phone's volume keys; there
 * is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public final class MainActivity extends Activity {
    private PanelLink link;
    private AudioLink sound;
    private PanelView panel;
    private HomeReady homeReady;
    private ImageButton bootSettingsBtn;
    private boolean iosCurrentlyVisible;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Setup.needed(this)) {  // a device not set up yet: the guide first
            startActivity(new Intent(this, SetupActivity.class));
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole screen, under the system bars (hidden, onWindowFocusChanged) and around
        // a camera cutout, as the phone's own panel goes around its.
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
        if (android.os.Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        FrameLayout container = new FrameLayout(this);
        panel = new PanelView(this);
        link = new PanelLink(panel);
        panel.setLink(link);
        homeReady = new HomeReady(this, panel);
        container.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Boot-Time Floating Settings Gear Icon: pops up smoothly while iOS is booting,
        // fades out once iOS Home Screen appears (unless pinned in Settings).
        bootSettingsBtn = buildBootSettingsButton();
        FrameLayout.LayoutParams btnLp = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP | Gravity.END);
        btnLp.topMargin = dp(20);
        btnLp.rightMargin = dp(16);
        container.addView(bootSettingsBtn, btnLp);
        container.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getSystemWindowInsetTop();
            int right = insets.getSystemWindowInsetRight();
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) bootSettingsBtn.getLayoutParams();
            lp.topMargin = Math.max(dp(16), top + dp(12));
            lp.rightMargin = Math.max(dp(16), right + dp(16));
            bootSettingsBtn.setLayoutParams(lp);
            return insets;
        });

        panel.setUiListener(new PanelView.UiListener() {
            @Override
            public void onIosVisibilityChanged(boolean iosVisible) {
                iosCurrentlyVisible = iosVisible;
                updateSettingsOverlay(true);
            }

            @Override
            public void onSettingsGesture() {
                openSettings();
            }
        });

        setContentView(container);
        updateSettingsOverlay(false);
        if (android.os.Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (android.os.Build.VERSION.SDK_INT >= 33) takeBack();
        if (savedInstanceState == null) Installer.handle(this, getIntent());  // IPA files (InstallActivity)
    }

    private ImageButton buildBootSettingsButton() {
        ImageButton btn = new ImageButton(this);
        btn.setImageResource(R.drawable.ic_settings);
        btn.setContentDescription(getString(R.string.settings_title));
        btn.setScaleType(ImageButton.ScaleType.CENTER_INSIDE);
        btn.setPadding(dp(11), dp(11), dp(11), dp(11));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xCC141715);
        bg.setStroke(dp(1), 0x883DDC84);
        btn.setBackground(bg);
        btn.setElevation(dp(8));
        btn.setAlpha(0f);
        btn.setScaleX(0.85f);
        btn.setScaleY(0.85f);
        btn.setOnClickListener(v -> openSettings());
        return btn;
    }

    private void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class));
    }

    private void updateSettingsOverlay(boolean animate) {
        if (bootSettingsBtn == null) return;
        DeviceProfile.Config cfg = DeviceProfile.load(this);
        boolean shouldShow = (!iosCurrentlyVisible && cfg.bootSettingsIcon) || cfg.pinnedCornerPill;
        bootSettingsBtn.animate().cancel();
        if (shouldShow) {
            float targetAlpha = (iosCurrentlyVisible && cfg.pinnedCornerPill) ? 0.55f : 0.96f;
            bootSettingsBtn.setVisibility(View.VISIBLE);
            if (animate) {
                bootSettingsBtn.animate()
                        .alpha(targetAlpha)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(220)
                        .start();
            } else {
                bootSettingsBtn.setAlpha(targetAlpha);
                bootSettingsBtn.setScaleX(1f);
                bootSettingsBtn.setScaleY(1f);
            }
        } else {
            if (animate && bootSettingsBtn.getVisibility() == View.VISIBLE) {
                bootSettingsBtn.animate()
                        .alpha(0f)
                        .scaleX(0.85f)
                        .scaleY(0.85f)
                        .setDuration(250)
                        .withEndAction(() -> bootSettingsBtn.setVisibility(View.GONE))
                        .start();
            } else {
                bootSettingsBtn.setAlpha(0f);
                bootSettingsBtn.setVisibility(View.GONE);
            }
        }
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        Installer.handle(this, intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        DeviceProfile.Config cfg = DeviceProfile.load(this);
        int glassPermille = Math.round(cfg.glassScale * 1000f);
        boolean adaptive = cfg.glassAdaptive && !DeviceProfile.THERMAL_OFF.equals(cfg.thermalPolicy);
        DisplayLink.configureTuning(cfg.adpfEnabled, cfg.vsyncEnabled, glassPermille, adaptive);
        updateSettingsOverlay(true);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        DeviceProfile.Config cfg = DeviceProfile.load(this);
        if (!DeviceProfile.THERMAL_OFF.equals(cfg.thermalPolicy)) {
            DisplayLink.reportTrimMemory(level);
        }
    }

    /** A back with no gesture to follow: nothing on iOS; with no iOS on the panel, out of the app. */
    private void backWithoutGesture() {
        if (!panel.showsIos()) moveTaskToBack(true);
    }

    /**
     * Android's back gesture from the left edge is iOS's, as it happens: the system tells how
     * the finger moves from the moment it takes the gesture, and the panel's finger moves with
     * it (PanelView.backStart). One from the right edge (iOS has none there) and a back with
     * no gesture (the button, which gets onBackInvoked alone) are backWithoutGesture: nothing,
     * or with no iOS on the panel, out of the app.
     */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;  // a gesture under way, which iOS takes

                    @Override
                    public void onBackStarted(BackEvent e) {
                        // iOS has no back from the right edge: that one ends in backWithoutGesture.
                        following = e.getSwipeEdge() != BackEvent.EDGE_RIGHT && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following;
                        following = false;
                        if (wasFollowing) panel.backEnd(true);
                        else backWithoutGesture();
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backWithoutGesture);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // Before Android 13 back is a key (from 13 on, onCreate's callback has it), with nothing
        // of the gesture before its end.
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backWithoutGesture();
            return true;
        }
        int usage;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP: usage = PanelLink.USAGE_VOLUME_UP; break;
            case KeyEvent.KEYCODE_VOLUME_DOWN: usage = PanelLink.USAGE_VOLUME_DOWN; break;
            default: return super.dispatchKeyEvent(e);
        }
        if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
            link.key(usage, e.getAction() == KeyEvent.ACTION_DOWN);
        return true;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            c.hide(WindowInsets.Type.systemBars());
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {  // (it looks for a running system over the network first)
            boolean first = Setup.firstBoot(app);  // before the boot: it makes what tells
            Kernel.State state = Kernel.boot(app);
            homeReady.start();  // after the boot: a new one has removed what the last said
            if (state == Kernel.State.FAILED)
                panel.setStatus(app.getString(R.string.status_failed), app.getString(R.string.status_failed_detail));
            else if (first)
                panel.setStatus(app.getString(R.string.status_first_boot), app.getString(R.string.status_first_boot_detail));
        }, "boot").start();
        link.start();
        sound = new AudioLink();
        sound.start(DeviceProfile.load(this).nativeAaudio);
    }

    @Override
    protected void onStop() {
        sound.stop();
        link.stop();
        homeReady.stop();
        link = new PanelLink(panel);
        panel.setLink(link);
        super.onStop();
    }
}
