package com.gammaos.secondaryhome;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

/**
 * The pages side by side. The field stays still behind them while they slide; the page marks and
 * an open sheet are drawn over everything. A page follows a finger that moves mostly sideways and
 * turns over once the finger lifts past 150 units (and more sideways than up or down twice over);
 * a tap on a mark goes to its page. A page that holds a slider or drags its grid asks the pager to
 * keep out of the gesture (requestDisallowInterceptTouchEvent). Pages settle in 0.28 s on a
 * smoothstep, as in the home; with Reduce Motion they jump.
 */
final class CcPager extends ViewGroup {
    /** A modal layer over the pages and the marks: the picker or the capture sheet. */
    interface Sheet {
        void draw(CcLook l);

        /** A tap at (x, y) in units. False closes the sheet. */
        boolean tap(CcLook l, float x, float y);

        default void opened(CcPager pager) { }

        default void closed() { }
    }

    interface Listener {
        void onPageChanged(int page);
    }

    private static final long SLIDE_MS = 280;
    private static final float SWIPE = 150f;
    private static final float DOT_Y = 556f;

    private final CcLook mLook;
    private final CcBackdrop mBackdrop;
    private Listener mListener;
    private Sheet mSheet;

    private int mPage;
    private float mOffset;            // in pages; equals mPage once settled
    private ValueAnimator mAnim;

    private float mDownX, mDownY;     // pixels, where the finger went down
    private float mAnchorX, mFrom;    // where a drag took hold, and the offset then
    private boolean mDragging, mDotTap, mSheetTouch;
    private int mDotDown = -1;

    CcPager(Context ctx, CcLook look, CcBackdrop backdrop) {
        super(ctx);
        mLook = look;
        mBackdrop = backdrop;
        setWillNotDraw(false);
    }

    void setListener(Listener l) {
        mListener = l;
    }

    int page() {
        return mPage;
    }

    boolean settled() {
        return (mAnim == null || !mAnim.isRunning()) && !mDragging && mOffset == mPage;
    }

    // ------------------------------------------------------------------ sheets

    Sheet sheet() {
        return mSheet;
    }

    void showSheet(Sheet s) {
        closeSheet();
        mSheet = s;
        s.opened(this);
        invalidate();
    }

    void closeSheet() {
        final Sheet s = mSheet;
        if (s == null) return;
        mSheet = null;
        s.closed();
        invalidate();
    }

    // ------------------------------------------------------------------ pages

    void setPage(int page, boolean animate) {
        page = Math.max(0, Math.min(getChildCount() - 1, page));
        final boolean changed = page != mPage;
        mPage = page;
        if (mAnim != null) mAnim.cancel();
        mAnim = null;
        if (!animate || mLook.col.reduceMotion || getWidth() <= 0) {
            mOffset = page;
            placePages();
        } else {
            final float from = mOffset, dist = Math.abs(page - from);
            if (dist < 1e-4f) {
                mOffset = page;
                placePages();
            } else {
                final ValueAnimator a = ValueAnimator.ofFloat(from, page);
                a.setDuration(Math.round(SLIDE_MS * Math.max(.35f, Math.min(1f, dist))));
                a.setInterpolator(t -> t * t * (3f - 2f * t));
                a.addUpdateListener(v -> {
                    mOffset = (float) v.getAnimatedValue();
                    placePages();
                });
                mAnim = a;
                a.start();
            }
        }
        if (changed && mListener != null) mListener.onPageChanged(page);
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        final int w = MeasureSpec.getSize(wSpec), h = MeasureSpec.getSize(hSpec);
        setMeasuredDimension(w, h);
        final int cw = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY);
        final int ch = MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY);
        for (int i = 0; i < getChildCount(); i++) getChildAt(i).measure(cw, ch);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        mLook.layout(w, h);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        final int w = r - l, h = b - t;
        for (int i = 0; i < getChildCount(); i++) getChildAt(i).layout(0, 0, w, h);
        placePages();
    }

    private void placePages() {
        final int w = getWidth();
        for (int i = 0; i < getChildCount(); i++) {
            final View v = getChildAt(i);
            v.setTranslationX((i - mOffset) * w);
            // a page out of sight is neither drawn nor touched
            v.setVisibility(Math.abs(i - mOffset) < 1f ? VISIBLE : INVISIBLE);
        }
        invalidate();
    }

    // ------------------------------------------------------------------ drawing

    @Override
    protected void dispatchDraw(Canvas c) {
        mBackdrop.draw(c, getWidth(), getHeight(), mLook.col);
        super.dispatchDraw(c);
        mLook.begin(c);
        drawDots();
        if (mSheet != null) mSheet.draw(mLook);
    }

    /** How far page i is in view, 1 when it fills the panel. */
    private float act(int i) {
        return Math.max(0f, Math.min(1f, 1f - Math.abs(mOffset - i)));
    }

    /**
     * The page marks under the sliders: the current one a short bar in the accent, fading across
     * with the slide so the mark follows the finger (the home's renderCcPageDots).
     */
    private void drawDots() {
        final int n = getChildCount();
        if (n < 2) return;
        final float s = mLook.s, d = Math.max(3f, 5f * s) / s;   // units
        float total = 0f;
        for (int i = 0; i < n; i++) total += d + 13f * act(i);
        total += 9f * (n - 1);
        float x = mLook.uw * .5f - total * .5f;
        final int mut = mLook.col.muted, acc = mLook.col.accent;
        for (int i = 0; i < n; i++) {
            final float a = act(i), w = d + 13f * a;
            mLook.round(x, DOT_Y - d * .5f, w, d, d * .5f, CcColour.mix(mut, acc, a), .45f + .55f * a);
            x += w + 9f;
        }
    }

    /** The mark nearest a point (pixels), or -1 when the point is not on the marks. */
    private int dotAt(float px, float py) {
        final int n = getChildCount();
        if (n < 2 || mSheet != null) return -1;
        final float s = mLook.s, ux = px / s, uy = py / s;
        if (Math.abs(uy - DOT_Y) > 20f) return -1;
        final float d = Math.max(3f, 5f * s) / s;
        float total = 0f;
        for (int i = 0; i < n; i++) total += d + 13f * act(i);
        total += 9f * (n - 1);
        float x = mLook.uw * .5f - total * .5f;
        int best = -1;
        float bestDist = 24f;
        for (int i = 0; i < n; i++) {
            final float w = d + 13f * act(i), centre = x + w * .5f, dist = Math.abs(ux - centre);
            if (dist <= bestDist) {
                bestDist = dist;
                best = i;
            }
            x += w + 9f;
        }
        return best;
    }

    // ------------------------------------------------------------------ touch

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                mDownX = e.getX();
                mDownY = e.getY();
                mDragging = false;
                mDotTap = false;
                mSheetTouch = false;
                if (mSheet != null) {
                    mSheetTouch = true;        // the sheet is modal: the page under it sees nothing
                    return true;
                }
                if (mAnim != null && mAnim.isRunning()) {
                    // a finger on a sliding page takes hold of it where it is
                    mAnim.cancel();
                    mAnim = null;
                    beginDrag(e.getX());
                    return true;
                }
                mDotDown = dotAt(mDownX, mDownY);
                if (mDotDown >= 0) {
                    mDotTap = true;
                    return true;
                }
                return false;
            case MotionEvent.ACTION_MOVE: {
                // a gesture that began before a sheet opened (the hold that opened it) runs out on its page
                if (mSheet != null) return false;
                final float dx = (e.getX() - mDownX) / mLook.s, dy = (e.getY() - mDownY) / mLook.s;
                if (Math.abs(dx) > CcPage.TAP_SLOP && Math.abs(dx) > 2f * Math.abs(dy)) {
                    beginDrag(e.getX());
                    return true;
                }
                return false;
            }
            default:
                return false;
        }
    }

    private void beginDrag(float x) {
        mDragging = true;
        mAnchorX = x;
        mFrom = mOffset;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        final int w = Math.max(1, getWidth());
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                return true;
            case MotionEvent.ACTION_MOVE:
                if (mDragging) {
                    final float off = mFrom - (e.getX() - mAnchorX) / w;
                    mOffset = Math.max(-.15f, Math.min(getChildCount() - .85f, off));
                    placePages();
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                final boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                final float dx = (e.getX() - mDownX) / mLook.s, dy = (e.getY() - mDownY) / mLook.s;
                if (mSheetTouch) {
                    mSheetTouch = false;
                    final Sheet s = mSheet;
                    if (up && s != null && dx * dx + dy * dy < CcPage.TAP_SLOP * CcPage.TAP_SLOP
                            && !s.tap(mLook, mDownX / mLook.s, mDownY / mLook.s)) {
                        if (mSheet == s) closeSheet();
                    }
                    invalidate();
                    return true;
                }
                if (mDotTap) {
                    mDotTap = false;
                    if (up && dotAt(e.getX(), e.getY()) == mDotDown && mDotDown >= 0) setPage(mDotDown, true);
                    return true;
                }
                if (mDragging) {
                    mDragging = false;
                    int target = Math.round(mOffset);
                    if (up && Math.abs(dx) > SWIPE && Math.abs(dx) > 2f * Math.abs(dy)) {
                        target = dx < 0 ? mPage + 1 : mPage - 1;
                    } else if (Math.abs(mOffset - mPage) < .5f) {
                        target = mPage;
                    }
                    setPage(target, true);
                }
                return true;
            }
            default:
                return true;
        }
    }
}
