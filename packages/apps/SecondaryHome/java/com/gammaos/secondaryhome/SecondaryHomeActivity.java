package com.gammaos.secondaryhome;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.view.Display;
import android.view.WindowManager;

/**
 * The home of the secondary (bottom) display in Android mode: it shows the Control Centre
 * ({@link CcPanel}) while nothing else runs on that panel. Over a running app the same centre is
 * shown by {@link OverlayService} instead, as a window, so the app is not paused.
 *
 * A change of language or font size makes the activity again (the manifest does not take those
 * changes itself), and the new one reads the words and the size afresh.
 */
public class SecondaryHomeActivity extends Activity {
    private CcPanel mPanel;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final Configuration cfg = getResources().getConfiguration();
        CcText.setLocale(cfg.getLocales().get(0));
        final Display own = getDisplay();
        final int ownId = own != null ? own.getDisplayId() : Display.DEFAULT_DISPLAY;
        mPanel = new CcPanel(this, ownId, false, new CcPanel.Shell() {
            @Override
            public void startOnOwnDisplay(Intent intent) {
                // started from this activity, the app opens on this (the secondary) display
                startActivity(intent);
            }

            @Override
            public void onAppStarted() {
            }

            @Override
            public void hideOverlay() {
            }
        });
        setContentView(mPanel);
        // Touch only, as the home's Control Centre: a focusable window would make this display
        // the focused one on the first tap, and every pad key after that would leave the game
        // on the top screen.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
    }

    @Override
    protected void onDestroy() {
        mPanel.destroy();
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mPanel.resume();
        mPanel.enter(false);
    }

    @Override
    protected void onPause() {
        mPanel.pause();
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // HOME pressed on this display: the dashboard, as in the home
        mPanel.showDashboard();
    }
}
