package com.gammaos.secondaryhome;

import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

/**
 * The sheet that waits for a press: the button that calls the Control Centre, or the two buttons
 * of the combination. The pad goes to the framework, not to this window, so the framework catches
 * the press for us: the sheet clears sys.gammaos.cc.captured and sets sys.gammaos.cc.capture to
 * the uptime it waits until; PhoneWindowManager then takes every press (and its release), even
 * one of the button in use, and writes what is held into captured, "a" or "a+b". A sheet that
 * dies leaves nothing behind: the time simply passes. The home's renderCcCapture.
 */
final class CaptureSheet implements CcPager.Sheet {
    private static final String TAG = "SecondaryHome";
    static final String PROP_CAPTURE = "sys.gammaos.cc.capture";
    static final String PROP_CAPTURED = "sys.gammaos.cc.captured";
    static final int BUTTON = 1, COMBINATION = 2;
    private static final long WAIT_MS = 10_000;
    private static final long POLL_MS = 100;
    private static final float W = 500, H = 250;
    private static final String[] PILL = {"Use none", "Cancel", "Console's own"};

    private final int mWhich;
    private final float[] mR = new float[4];
    private CcPager mPager;
    private long mStart;
    private int mFirst;             // the first button of a combination, while it waits for the second
    private int mShownLeft = -1;
    private boolean mOpen;
    private final Runnable mPoll = this::poll;

    CaptureSheet(int which) {
        mWhich = which;
    }

    @Override
    public void opened(CcPager pager) {
        mPager = pager;
        mOpen = true;
        mStart = SystemClock.uptimeMillis();
        SystemProperties.set(PROP_CAPTURED, "");
        SystemProperties.set(PROP_CAPTURE, Long.toString(mStart + WAIT_MS));
        pager.postDelayed(mPoll, POLL_MS);
    }

    @Override
    public void closed() {
        if (!mOpen) return;
        mOpen = false;
        if (mPager != null) mPager.removeCallbacks(mPoll);
        SystemProperties.set(PROP_CAPTURE, "0");
    }

    private void poll() {
        if (!mOpen) return;
        final long now = SystemClock.uptimeMillis();
        final String v = SystemProperties.get(PROP_CAPTURED, "").trim();
        if (!v.isEmpty()) {
            final int plus = v.indexOf('+');
            final int a = parse(plus > 0 ? v.substring(0, plus) : v);
            if (mWhich == BUTTON && a > 0) {
                SystemProperties.set(CcButtons.PROP_KEY, Integer.toString(a));
                Log.i(TAG, "control centre: button set to " + a);
                mPager.closeSheet();
                return;
            }
            if (mWhich == COMBINATION) {
                final int b = plus > 0 ? parse(v.substring(plus + 1)) : 0;
                if (a > 0 && b > 0 && a != b) {
                    SystemProperties.set(CcButtons.PROP_COMBO, a + "+" + b);
                    Log.i(TAG, "control centre: combination set to " + a + "+" + b);
                    mPager.closeSheet();
                    return;
                }
                if (a > 0 && a != mFirst) {
                    mFirst = a;
                    mPager.invalidate();
                }
            }
        } else if (mFirst != 0) {
            mFirst = 0;   // the first button was let go before the second came
            mPager.invalidate();
        }
        if (now - mStart >= WAIT_MS) {
            mPager.closeSheet();   // nothing pressed in time: as Cancel
            return;
        }
        final int left = left(now);
        if (left != mShownLeft) mPager.invalidate();
        mPager.postDelayed(mPoll, POLL_MS);
    }

    private int left(long now) {
        return (int) Math.max(0, 10 - (now - mStart) / 1000);
    }

    private static int parse(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void rect(CcLook l) {
        mR[2] = W;
        mR[3] = H;
        mR[0] = (l.uw - W) * .5f;
        mR[1] = (l.uh - H) * .5f;
    }

    private int pills() {
        return mWhich == COMBINATION ? 2 : 3;
    }

    /** Pill i of n: 0 Use none, 1 Cancel, 2 the console's own button (not for a combination). */
    private void pill(int i, int n, float[] out) {
        final float gap = 10;
        out[2] = (W - 48 - gap * (n - 1)) / n;
        out[3] = 42;
        out[0] = mR[0] + 24 + i * (out[2] + gap);
        out[1] = mR[1] + H - 24 - out[3];
    }

    @Override
    public void draw(CcLook l) {
        rect(l);
        final float x = mR[0], y = mR[1];
        final boolean combo = mWhich == COMBINATION;
        l.sheet(x, y, W, H, CcText.caps(combo ? "Button combination" : "Control Centre button"));
        l.text(CcText.tr(combo ? "Hold the two buttons together" : "Press the button to use"), x + 24, y + 84, 24,
                CcText.REGULAR, CcColour.INK, 1f, CcLook.LEFT, W - 48);
        mShownLeft = left(SystemClock.uptimeMillis());
        final String status = combo && mFirst > 0 ? CcText.trf("%s + ...", CcButtons.name(mFirst))
                : CcText.trf("Waiting for a press: %d", mShownLeft);
        l.text(status, x + 24, y + 116, 14.5f, CcText.REGULAR, l.col.accent, 1f, CcLook.LEFT, W - 48);
        final int n = pills();
        final float[] p = new float[4];
        for (int i = 0; i < n; i++) {
            pill(i, n, p);
            l.round(p[0], p[1], p[2], p[3], p[3] * .5f, CcColour.WHITE, .085f);
            l.text(CcText.tr(PILL[i]), p[0] + p[2] * .5f, p[1] + 27, 15, CcText.MEDIUM, CcColour.INK, 1f,
                    CcLook.CENTRE, p[2] - 16);
        }
    }

    @Override
    public boolean tap(CcLook l, float px, float py) {
        rect(l);
        final boolean combo = mWhich == COMBINATION;
        final int n = pills();
        final float[] p = new float[4];
        for (int i = 0; i < n; i++) {
            pill(i, n, p);
            if (px < p[0] || px > p[0] + p[2] || py < p[1] - 6 || py > p[1] + p[3] + 6) continue;
            if (i == 0) SystemProperties.set(combo ? CcButtons.PROP_COMBO : CcButtons.PROP_KEY, combo ? "" : "0");
            else if (i == 2) SystemProperties.set(CcButtons.PROP_KEY, "");   // back to the console's own
            return false;
        }
        // a tap outside the sheet cancels; inside, the sheet goes on waiting
        return px >= mR[0] && px <= mR[0] + W && py >= mR[1] && py <= mR[1] + H;
    }
}
