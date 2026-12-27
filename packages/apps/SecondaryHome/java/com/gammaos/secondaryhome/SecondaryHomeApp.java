package com.gammaos.secondaryhome;

import android.app.Application;
import android.hardware.display.DisplayManager;
import android.util.Log;
import android.view.Display;

/**
 * The process of the Control Centre. When it starts, nothing a process before it left behind
 * stays: no overlay is marked as shown (PhoneWindowManager would only ever hide it), and a bottom
 * panel left dark by Sleep screen is lit again.
 */
public final class SecondaryHomeApp extends Application {
    private static final String TAG = "SecondaryHome";

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            final DisplayManager dm = getSystemService(DisplayManager.class);
            if (dm != null) {
                for (Display d : dm.getDisplays()) OverlayService.mark(d.getDisplayId(), false);
            }
            OverlayService.mark(CcState.bottomDisplay(this), false);
            CcPanel.restoreAfterDeath();
        } catch (Throwable t) {
            Log.w(TAG, "start-up clean up failed", t);
        }
    }
}
