package com.gammaos.secondaryhome;

import android.content.Context;
import android.os.SystemClock;
import android.view.MotionEvent;

import java.util.List;

/**
 * The second page: the apps that can be opened on this screen, as a grid of six columns that
 * scrolls inside its window. A list longer than the window says so: a scroll bar at the right,
 * the rows fading at the edge they go on past, and a chevron there. The home's renderCcApps.
 */
final class AppsView extends CcPage {
    private static final float MARGIN = CcLook.MARGIN;
    static final float TOP = 146, BOT = 536, ROW = 118;
    static final int COLS = 6;
    private static final float ICON = 64;
    /** The fling: how fast it dies out (per second), its top speed and where it stops (units per second). */
    private static final float DECAY = 4.5f, MAX_SPEED = 4200f, STOP_SPEED = 12f;

    private float mScroll, mVel;
    private boolean mDrag;
    private float mDownX, mDownY, mLastY;
    private long mLastMs;
    private long mFlingNs;
    private int mPressApp = -1;
    /** A test may repeat the list up to this many entries (sys.gammaos.nano.cc.test apps=N). */
    private int mRepeatTo;

    private final Runnable mFling = this::flingStep;

    AppsView(Context ctx, Host host) {
        super(ctx, host, "cc-apps");
    }

    private float cellW() {
        return (mLook.uw - 2 * MARGIN) / COLS;
    }

    private int count() {
        final int n = mHost.apps().size();
        return n > 0 && mRepeatTo > n ? mRepeatTo : n;
    }

    private AppEntry entry(int i) {
        final List<AppEntry> apps = mHost.apps();
        return apps.get(i % apps.size());
    }

    private float maxScroll() {
        final int rows = (count() + COLS - 1) / COLS;
        return Math.max(0f, rows * ROW - (BOT - TOP));
    }

    private float scroll() {
        return Math.min(Math.max(mScroll, 0f), maxScroll());
    }

    private int appAt(float x, float y) {
        if (y < TOP || y > BOT || x < MARGIN || x >= mLook.uw - MARGIN) return -1;
        final int col = (int) ((x - MARGIN) / cellW());
        final int row = (int) ((y - TOP + scroll()) / ROW);
        if (col < 0 || col >= COLS || row < 0) return -1;
        final int i = row * COLS + col;
        return i < count() ? i : -1;
    }

    // ------------------------------------------------------------------ drawing

    @Override
    protected long fixedSig() {
        return 7;
    }

    @Override
    protected void drawFixed() {
        final CcLook l = mLook;
        l.brand();
        l.title(CcText.caps("Bottom screen"), "", CcText.tr("Open an app down here"), l.uw - MARGIN);
        l.foot(CcText.tr("The app opens on this screen. The top screen keeps what it shows."));
    }

    @Override
    protected long liveSig() {
        final CcState st = mHost.state();
        long h = mix(11, st.battPct * 7L + st.battState);
        h = mix(h, st.clock);
        h = mix(h, Math.round(scroll() * 4));
        h = mix(h, mHost.appsVersion() * 4096L + count());
        return mix(h, mPressApp);
    }

    @Override
    protected void drawLive() {
        final CcLook l = mLook;
        l.status(mHost.state());
        final int n = count();
        final float cw = cellW(), viewH = BOT - TOP, mx = maxScroll(), scroll = scroll();
        l.clip(0, TOP, l.uw, BOT);
        for (int i = 0; i < n; i++) {
            final int col = i % COLS, row = i / COLS;
            final float y = TOP + row * ROW - scroll;
            if (y + ROW < TOP || y > BOT) continue;
            final float cellX = MARGIN + col * cw, icx = cellX + cw * .5f;
            // a row going out of the window fades as it leaves
            final float over = Math.max(TOP - (y + 4), (y + ROW - 10) - BOT);
            final float ea = over <= 0 ? 1f : Math.max(0f, Math.min(1f, 1f - over / 78f)), ra = ea * ea;
            if (ra <= .01f) continue;
            final AppEntry e = entry(i);
            if (i == mPressApp) l.round(cellX + 4, y + 2, cw - 8, ROW - 8, 16, CcColour.WHITE, .09f);
            if (e.icon != null) {
                l.picture(e.icon, icx - ICON * .5f, y + 10, ICON, ra);
            } else {   // no icon: a plain tile with the app's initial
                l.round(icx - ICON * .5f, y + 10, ICON, ICON, 18, CcColour.WHITE, .08f * ra);
                l.text(e.initial, icx, y + 52, 26, CcText.MEDIUM, CcColour.INK, ra, CcLook.CENTRE, 0f);
            }
            l.text(e.label, icx, y + 96, 13, CcText.MEDIUM, CcColour.INK, ra, CcLook.CENTRE, cw - 14);
        }
        l.unclip();
        if (mx > 0f) {
            // the scroll bar: how much of the list the window shows, and where it is
            final int rows = (n + COLS - 1) / COLS;
            final float contentH = rows * ROW;
            final float th = Math.max(36f, viewH * viewH / contentH), ty = TOP + (viewH - th) * (scroll / mx);
            final float bx = l.uw - 15, bw = Math.max(2f / l.s, 3f);
            l.round(bx, TOP, bw, viewH, bw * .5f, l.col.muted, .14f);
            l.round(bx, ty, bw, th, bw * .5f, l.col.accent, .95f);
            // a chevron on the edge more rows lie past
            final float cs = 22, ccx = l.uw * .5f;
            if (scroll < mx - 1f && CcLook.iconBitmap("chev") != null) {
                l.round(ccx - 21, BOT - 27, 42, 24, 12, CcColour.SHADE, .78f);
                l.icon("chev", ccx - cs * .5f, BOT - 26, cs, l.col.accent, 1f, 90f);
            }
            if (scroll > 1f && CcLook.iconBitmap("chev") != null) {
                l.round(ccx - 21, TOP + 3, 42, 24, 12, CcColour.SHADE, .78f);
                l.icon("chev", ccx - cs * .5f, TOP + 4, cs, l.col.accent, 1f, -90f);
            }
        }
    }

    // ------------------------------------------------------------------ touch

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        final float x = ux(e), y = uy(e);
        final long now = SystemClock.uptimeMillis();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownX = x;
                mDownY = y;
                mVel = 0f;                 // a touch stops a fling
                removeCallbacks(mFling);
                mDrag = false;
                mLastY = y;
                mLastMs = now;
                mPressApp = appAt(x, y);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE: {
                final float dx = x - mDownX, dy = y - mDownY;
                if (moved(dx, dy) && mPressApp >= 0) {
                    mPressApp = -1;
                    invalidate();
                }
                // the grid follows a finger that moves up or down
                if (!mDrag && Math.abs(dy) > 16f && Math.abs(dy) > Math.abs(dx)) {
                    mDrag = true;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    mLastY = y;
                    mLastMs = now;
                }
                if (mDrag) {
                    final float step = mLastY - y;
                    mScroll = Math.min(Math.max(mScroll + step, 0f), maxScroll());
                    final float dt = Math.max(.004f, (now - mLastMs) / 1000f);
                    mVel = .6f * mVel + .4f * (step / dt);   // smoothed, for the fling
                    mLastY = y;
                    mLastMs = now;
                    invalidate();
                }
                return true;
            }
            case MotionEvent.ACTION_UP: {
                final int pressed = mPressApp;
                mPressApp = -1;
                if (mDrag) {
                    mDrag = false;
                    if (now - mLastMs > 90) mVel = 0f;   // the finger had stopped: no fling
                    mVel = Math.max(-MAX_SPEED, Math.min(MAX_SPEED, mVel));
                    startFling();
                } else if (!moved(x - mDownX, y - mDownY)) {
                    final int i = appAt(mDownX, mDownY);
                    if (i >= 0 && i == pressed) mHost.launch(entry(i));
                }
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                mPressApp = -1;
                if (mDrag) {
                    mDrag = false;
                    startFling();
                }
                invalidate();
                return true;
            default:
                return true;
        }
    }

    private void startFling() {
        if (Math.abs(mVel) <= 1f) {
            mVel = 0f;
            return;
        }
        mFlingNs = System.nanoTime();
        removeCallbacks(mFling);
        postOnAnimation(mFling);
    }

    private void flingStep() {
        final long t = System.nanoTime();
        final float dt = Math.min(.05f, (t - mFlingNs) / 1e9f);
        mFlingNs = t;
        final float mx = maxScroll();
        mScroll += mVel * dt;
        mVel *= (float) Math.exp(-DECAY * dt);
        if (Math.abs(mVel) < STOP_SPEED) mVel = 0f;
        if (mScroll < 0f) {
            mScroll = 0f;
            mVel = 0f;
        }
        if (mScroll > mx) {
            mScroll = mx;
            mVel = 0f;
        }
        invalidate();
        if (mVel != 0f) postOnAnimation(mFling);
    }

    /** The test hook's scroll=N. */
    void scrollTo(float units) {
        removeCallbacks(mFling);
        mVel = 0f;
        mScroll = units;
        invalidate();
    }

    /** The test hook's apps=N: the list repeated up to n entries. */
    void repeatTo(int n) {
        mRepeatTo = n;
        invalidate();
    }

    /** The list changed: keep the scroll inside it. */
    void listChanged() {
        mScroll = scroll();
        invalidate();
    }

    void reset() {
        removeCallbacks(mFling);
        mVel = 0f;
        mDrag = false;
        mPressApp = -1;
    }
}
