package com.gammaos.secondaryhome;

import android.app.ActivityOptions;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.IBinder;
import android.os.SystemProperties;
import android.util.Log;
import android.view.ContextThemeWrapper;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;

/**
 * Floats the Control Centre over an app on the bottom panel, in a system overlay window on that
 * display, so the app underneath stays resumed (it only loses window focus while the centre is
 * up). The Control Centre button toggles it through PhoneWindowManager (TOGGLE_OVERLAY, with the
 * display in the int extra "display"); this process runs as system, so the window type needs no
 * app op. Nothing here runs in nano mode, where the home owns the panel.
 *
 * sys.gammaos.cc_overlay.<display> is "1" exactly while the window is up: PhoneWindowManager asks
 * it before anything else, to hide the centre rather than look at what lies under it.
 */
public final class OverlayService extends Service {
    private static final String TAG = "SecondaryHome";

    public static final String ACTION_SHOW = "com.gammaos.secondaryhome.SHOW_OVERLAY";
    public static final String ACTION_HIDE = "com.gammaos.secondaryhome.HIDE_OVERLAY";
    public static final String ACTION_TOGGLE = "com.gammaos.secondaryhome.TOGGLE_OVERLAY";
    public static final String EXTRA_DISPLAY = "display";
    static final String PROP_SHOWN = "sys.gammaos.cc_overlay.";

    private WindowManager mWm;
    private CcPanel mPanel;
    private int mDisplayId = -1;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final String action = intent != null ? intent.getAction() : null;
        int display = intent != null ? intent.getIntExtra(EXTRA_DISPLAY, -1) : -1;
        if (display < 0) display = CcState.bottomDisplay(this);
        if (ACTION_SHOW.equals(action)) {
            show(display);
        } else if (ACTION_HIDE.equals(action)) {
            hide();
        } else if (ACTION_TOGGLE.equals(action)) {
            if (mPanel != null && mDisplayId == display) hide();
            else show(display);
        } else if (mPanel == null) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        // the window is not made again for a new language or font size: the panel follows itself
        if (mPanel != null) mPanel.onConfig(c);
    }

    @Override
    public void onDestroy() {
        remove();
        super.onDestroy();
    }

    static void mark(int display, boolean shown) {
        if (display < 0) return;
        final String key = PROP_SHOWN + display;
        final String want = shown ? "1" : "0";
        if (!want.equals(SystemProperties.get(key, "0"))) SystemProperties.set(key, want);
    }

    private void show(int displayId) {
        if (mPanel != null) {
            if (mDisplayId == displayId) return;
            remove();   // asked for on another panel: away from the first one
        }
        final Display display = displayId >= 0
                ? getSystemService(DisplayManager.class).getDisplay(displayId) : null;
        if (display == null) {
            Log.w(TAG, "overlay: display " + displayId + " is gone");
            mark(displayId, false);
            stopSelf();
            return;
        }
        try {
            final Context winCtx = createWindowContext(display,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
            final Context themed = new ContextThemeWrapper(winCtx, R.style.Theme_SecondaryHome);
            CcText.setLocale(winCtx.getResources().getConfiguration().getLocales().get(0));
            mWm = winCtx.getSystemService(WindowManager.class);
            mDisplayId = displayId;
            mPanel = new CcPanel(themed, displayId, true, mShell);
            final WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    // Touch only, as the home's Control Centre: a focusable window would make the
                    // bottom display the focused one on the first tap, and every pad key after
                    // that would leave the game on the top screen.
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.OPAQUE);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.setTitle("SecondaryHomeOverlay");
            lp.setFitInsetsTypes(0);
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            mWm.addView(mPanel, lp);
            mark(displayId, true);
            mPanel.resume();
            mPanel.enter(true);
            Log.i(TAG, "overlay: control centre over display " + displayId);
        } catch (Throwable t) {
            Log.w(TAG, "overlay: cannot show the control centre", t);
            final CcPanel p = mPanel;
            mPanel = null;
            if (p != null) {
                p.destroy();
                try {
                    if (p.isAttachedToWindow()) mWm.removeViewImmediate(p);
                } catch (Throwable ignored) {
                }
            }
            mark(displayId, false);
            stopSelf();
        }
    }

    private void hide() {
        remove();
        stopSelf();
    }

    /** The window away, the panel ended and the mark cleared. */
    private void remove() {
        final CcPanel p = mPanel;
        final int display = mDisplayId;
        mPanel = null;
        mDisplayId = -1;
        if (p != null) {
            try {
                p.pause();
                p.destroy();
                mWm.removeViewImmediate(p);
            } catch (Throwable t) {
                Log.w(TAG, "overlay: remove failed", t);
            }
            Log.i(TAG, "overlay: control centre hidden");
        }
        mark(display, false);
    }

    private final CcPanel.Shell mShell = new CcPanel.Shell() {
        @Override
        public void startOnOwnDisplay(Intent intent) {
            final ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchDisplayId(mDisplayId);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent, opts.toBundle());
        }

        @Override
        public void onAppStarted() {
            hide();
        }

        @Override
        public void hideOverlay() {
            hide();
        }
    };
}
