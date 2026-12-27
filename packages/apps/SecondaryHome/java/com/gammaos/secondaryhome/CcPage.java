package com.gammaos.secondaryhome;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import java.util.List;

/**
 * One page of the Control Centre. It draws on a clear background (the pager puts the field behind
 * all pages, so it stays still while they slide) in two layers, as the home bakes its own: the
 * fixed one is recorded once and replayed, and made again only when its signature changes (the
 * tiles' states, whose screens these are, the colours, the size, the language); the live one (the
 * clock, the readings, the sliders, a press) is drawn over it every frame.
 */
abstract class CcPage extends View {
    /** What the pages need from the panel that holds them. */
    interface Host {
        CcState state();
        CcLook look();
        boolean sleeping();
        void toggleSleep();
        /** The Exit app pill: the app on the other screen through the framework, or Close app. */
        void exitApp();
        void closeBottomApp();
        void backToApp();
        void screenshot();
        /** The bottom slider moved: the level a wake comes back to. */
        void brightnessMoved(int bottomLevel);
        void openPicker(int which);
        void openCapture(int which);
        List<AppEntry> apps();
        /** Grows when the list of apps changes. */
        int appsVersion();
        void launch(AppEntry e);
        void toggleDualMode();
        boolean overlayHost();
    }

    /** A press moved less than this (units) is a tap; a finger that moved more is a swipe or a scroll. */
    static final float TAP_SLOP = 28f;
    /** A press wash fades out over this long once the finger lifts. */
    private static final long PRESS_FADE_MS = 200;

    protected final Host mHost;
    protected final CcLook mLook;
    private final RenderNode mFixed;
    private long mFixedSig;
    private boolean mFixedMade;
    private long mDrawnLive = Long.MIN_VALUE;

    /** The tile, pill or row under the finger (a page's own numbering), -1 for none. */
    protected int mPress = -1;
    /** When the finger left it, 0 while it is still down. */
    private long mPressUpMs;

    CcPage(Context ctx, Host host, String name) {
        super(ctx);
        mHost = host;
        mLook = host.look();
        mFixed = new RenderNode(name);
    }

    /** Everything the fixed layer depends on, apart from the look (added here). */
    protected abstract long fixedSig();

    protected abstract void drawFixed();

    /** Everything the live layer shows, so a poll that changed nothing draws nothing. */
    protected abstract long liveSig();

    protected abstract void drawLive();

    private long fullFixedSig() {
        return CcLook.mix(CcLook.mix(fixedSig(), mLook.sig()), getWidth() * 65537L + getHeight());
    }

    @Override
    protected void onDraw(Canvas c) {
        final int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        if (c.isHardwareAccelerated()) {
            final long sig = fullFixedSig();
            if (!mFixedMade || sig != mFixedSig || !mFixed.hasDisplayList()) {
                mFixed.setPosition(0, 0, w, h);
                final RecordingCanvas rc = mFixed.beginRecording(w, h);
                try {
                    mLook.begin(rc);
                    drawFixed();
                } finally {
                    mFixed.endRecording();
                }
                mFixedSig = sig;
                mFixedMade = true;
            }
            c.drawRenderNode(mFixed);
        } else {
            mLook.begin(c);
            drawFixed();
        }
        mLook.begin(c);
        drawLive();
        mDrawnLive = liveSig();
        if (pressAlpha() > 0f && mPressUpMs > 0) postInvalidateOnAnimation();
    }

    /** After a poll: redraw only when something shown has changed. */
    void tick() {
        if (getWidth() <= 0 || getVisibility() != VISIBLE) return;
        if (liveSig() != mDrawnLive || !mFixedMade || fullFixedSig() != mFixedSig) invalidate();
    }

    /** Draw again from scratch (the look or the language changed). */
    void redo() {
        mFixedMade = false;
        invalidate();
    }

    // ---- the press wash -------------------------------------------------------------------

    protected void pressDown(int item) {
        mPress = item;
        mPressUpMs = 0;
        invalidate();
    }

    /** The finger left: the wash fades from here. */
    protected void pressUp() {
        if (mPress >= 0 && mPressUpMs == 0) {
            mPressUpMs = SystemClock.uptimeMillis();
            invalidate();
        }
    }

    /** The finger moved off: no wash at all. */
    protected void pressCancel() {
        if (mPress >= 0) {
            mPress = -1;
            mPressUpMs = 0;
            invalidate();
        }
    }

    /** The strength of the wash now, 1 while held, 0 once it has faded. */
    protected float pressAlpha() {
        if (mPress < 0) return 0f;
        if (mPressUpMs == 0) return 1f;
        final float t = (SystemClock.uptimeMillis() - mPressUpMs) / (float) PRESS_FADE_MS;
        if (t >= 1f) {
            mPress = -1;
            mPressUpMs = 0;
            return 0f;
        }
        return 1f - t;
    }

    // ---- units ------------------------------------------------------------------------------

    protected float ux(MotionEvent e) {
        return e.getX() / mLook.s;
    }

    protected float uy(MotionEvent e) {
        return e.getY() / mLook.s;
    }

    protected static boolean moved(float dx, float dy) {
        return dx * dx + dy * dy >= TAP_SLOP * TAP_SLOP;
    }

    /** One step of the hash the signatures are made with. */
    protected static long mix(long h, long v) {
        return CcLook.mix(h, v);
    }

    protected static long mix(long h, String v) {
        return CcLook.mix(h, v);
    }

    protected static long mix(long h, float v) {
        return CcLook.mix(h, Float.floatToIntBits(v));
    }
}
