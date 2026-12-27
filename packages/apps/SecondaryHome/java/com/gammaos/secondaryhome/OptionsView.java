package com.gammaos.secondaryhome;

import android.content.Context;
import android.os.SystemProperties;
import android.view.MotionEvent;

/**
 * The third page, the bottom screen's options: Double Tap to Wake, Screen Timeout, and Dual Screen
 * Mode for the app that runs. The same properties as the home's options page (renderCcSettings),
 * so a choice made in either mode holds in both. The home's Screen Rotation row is not here: in
 * Android mode nothing would apply it.
 */
final class OptionsView extends CcPage {
    static final int[] TIMEOUT_MS = {0, 15000, 30000, 60000, 120000, 300000};
    private static final String[] TIMEOUT_LBL = {"Never", "15s", "30s", "1 min", "2 min", "5 min"};
    private static final int ROWS = 3;

    private float mDownX, mDownY;

    OptionsView(Context ctx, Host host) {
        super(ctx, host, "cc-options");
    }

    static boolean doubleTapWake() {
        return SystemProperties.getBoolean(CcState.PROP_DOUBLETAP, false);
    }

    static int sleepTimeoutMs() {
        return SystemProperties.getInt(CcState.PROP_TIMEOUT, 30000);
    }

    private static String timeoutLabel(int ms) {
        for (int k = 0; k < TIMEOUT_MS.length; k++) if (TIMEOUT_MS[k] == ms) return CcText.tr(TIMEOUT_LBL[k]);
        return (ms / 1000) + "s";
    }

    @Override
    protected long fixedSig() {
        final CcState.Ctx c = mHost.state().ctx;
        long h = mix(3, doubleTapWake() ? 1 : 0);
        h = mix(h, sleepTimeoutMs());
        h = mix(h, c.dualApp);
        h = mix(h, c.dualApp != null && CcPkgList.has(CcPkgList.PRIMARY, c.dualApp) ? 1 : 0);
        return mix(h, mPress);
    }

    @Override
    protected void drawFixed() {
        final CcLook l = mLook;
        l.brand();
        l.title(CcText.caps("Control Centre"), "", CcText.tr("Screen options"), l.uw - CcLook.MARGIN);
        final boolean dtw = doubleTapWake();
        final int tms = sleepTimeoutMs();
        l.row(0, "tap", CcText.tr("Double Tap to Wake"), CcText.tr("Two taps to wake the bottom screen"),
                CcText.tr(dtw ? "On" : "Off"), dtw, mPress == 0);
        l.row(1, "timer", CcText.tr("Screen Timeout"), CcText.tr("Auto-sleep the bottom screen when idle"),
                timeoutLabel(tms), tms > 0, mPress == 1);
        final String app = mHost.state().ctx.dualApp;
        final boolean can = app != null;
        final boolean on = can && CcPkgList.has(CcPkgList.PRIMARY, app);
        l.row(2, "dual", CcText.tr("Dual Screen Mode"),
                CcText.tr(can ? "The app uses both screens" : "For an app running from the home"),
                !can ? "-" : CcText.tr(on ? "On" : "Off"), on, mPress == 2);
        l.foot(CcText.tr("Tap a row to change"));
    }

    @Override
    protected long liveSig() {
        final CcState st = mHost.state();
        return mix(mix(5, st.battPct * 7L + st.battState), st.clock);
    }

    @Override
    protected void drawLive() {
        mLook.status(mHost.state());
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        final float x = ux(e), y = uy(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                mDownX = x;
                mDownY = y;
                final int r = mLook.rowAt(x, y, ROWS);
                if (r >= 0) pressDown(r);
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (moved(x - mDownX, y - mDownY)) pressCancel();
                return true;
            case MotionEvent.ACTION_UP:
                pressCancel();
                if (!moved(x - mDownX, y - mDownY)) tap(mLook.rowAt(mDownX, mDownY, ROWS));
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressCancel();
                return true;
            default:
                return true;
        }
    }

    private void tap(int row) {
        switch (row) {
            case 0:
                SystemProperties.set(CcState.PROP_DOUBLETAP, doubleTapWake() ? "0" : "1");
                break;
            case 1: {
                final int tms = sleepTimeoutMs();
                int idx = 0;
                for (int k = 0; k < TIMEOUT_MS.length; k++) if (TIMEOUT_MS[k] == tms) idx = k;
                SystemProperties.set(CcState.PROP_TIMEOUT, Integer.toString(TIMEOUT_MS[(idx + 1) % TIMEOUT_MS.length]));
                break;
            }
            case 2:
                mHost.toggleDualMode();
                break;
            default:
                return;
        }
        invalidate();
    }
}
