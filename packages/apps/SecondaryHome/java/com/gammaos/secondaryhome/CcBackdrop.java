package com.gammaos.secondaryhome;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;

import java.util.Random;

/**
 * The field behind the pages: the GammaOS home's backdrop in the console's colour. Its colours
 * are worked out on a coarse grid (as the home does) and spread over the panel once, on a worker,
 * with a grain of one step so the slow gradients do not band. Until that is ready the grid itself
 * is drawn, which is the same picture without the grain.
 */
final class CcBackdrop {
    private static final int GW = 64, GH = 36;

    private final Runnable mReady;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Paint mPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Rect mDst = new Rect();
    private Bitmap mCoarse, mFull;
    private CcColour mLook;
    private int mW, mH, mTurn;

    CcBackdrop(Runnable ready) { mReady = ready; }

    void draw(Canvas c, int w, int h, CcColour look) {
        if (w <= 0 || h <= 0) return;
        if (w != mW || h != mH || !look.same(mLook)) bake(w, h, look);
        if (mFull != null) {
            c.drawBitmap(mFull, 0, 0, null);
        } else {
            mDst.set(0, 0, w, h);
            c.drawBitmap(mCoarse, null, mDst, mPaint);
        }
    }

    void release() {
        mTurn++;
        mFull = null;
        mLook = null;
        mW = mH = 0;
    }

    private void bake(int w, int h, CcColour look) {
        mW = w;
        mH = h;
        mLook = look;
        mFull = null;
        final float[] grid = grid(look);
        final int[] px = new int[(GW + 1) * (GH + 1)];
        for (int i = 0; i < px.length; i++) {
            px[i] = Color.rgb(Math.round(grid[i * 3]), Math.round(grid[i * 3 + 1]), Math.round(grid[i * 3 + 2]));
        }
        mCoarse = Bitmap.createBitmap(px, GW + 1, GH + 1, Bitmap.Config.ARGB_8888);
        final int turn = ++mTurn;
        new Thread(() -> {
            final Bitmap full = spread(grid, w, h);
            mMain.post(() -> {
                if (turn != mTurn) return;   // the size or the colour moved on meanwhile
                mFull = full;
                mReady.run();
            });
        }, "SecondaryHome-field").start();
    }

    /** The colours at the grid's points, 0 to 255, three floats a point. */
    private static float[] grid(CcColour look) {
        final float[] out = new float[(GW + 1) * (GH + 1) * 3];
        final float[] c = new float[3], veil = new float[3];
        int n = 0;
        for (int y = 0; y <= GH; y++) {
            for (int x = 0; x <= GW; x++) {
                final float u = (float) x / GW, v = (float) y / GH;
                field(u, v, c);
                recolour(look.matrix, c);
                // the shade the text is read on: from the left, and the design's own wash
                final float al = u < .49f ? lerp(.37f, .04f, u / .49f)
                        : lerp(.04f, 0f, (u - .49f) / .51f);
                final float ar = (u < .52f ? lerp(.78f, .72f, u / .52f)
                        : lerp(.72f, .37f, (u - .52f) / .48f)) * .42f;
                veil[0] = 5 * al * (1 - ar) + 6 * ar;
                veil[1] = 16 * al * (1 - ar) + 13 * ar;
                veil[2] = 32 * al * (1 - ar) + 25 * ar;
                recolour(look.matrix, veil);
                final float keep = (1 - al) * (1 - ar);
                for (int k = 0; k < 3; k++) {
                    float o = c[k] * keep + veil[k];
                    if (look.contrast) o = o * .55f + (k == 0 ? 7 : k == 1 ? 16 : 33) * .45f;
                    out[n++] = Math.max(0f, Math.min(255f, o));
                }
            }
        }
        return out;
    }

    private static void field(float u, float v, float[] c) {
        final float p = (u + (v - .4f) * .3f) / 1.09f;
        if (p <= 0f) set(c, 3, 9, 20);
        else if (p < .36f) between(c, 3, 9, 20, 8, 29, 67, p / .36f);
        else if (p < .68f) between(c, 8, 29, 67, 12, 60, 125, (p - .36f) / .32f);
        else if (p < 1f) between(c, 12, 60, 125, 8, 27, 76, (p - .68f) / .32f);
        else set(c, 8, 27, 76);
        // the mist, right of the middle
        final float d = Math.min((float) Math.hypot(u - .81f, v - .42f), 1.25f) / .62f;
        if (d < .6f) {
            final float t = d / .6f;
            over(c, lerp(38, 22, t), lerp(100, 85, t), lerp(204, 176, t), lerp(.88f, .34f, t));
        } else if (d < 1f) {
            final float t = (d - .6f) / .4f;
            over(c, lerp(22, 16, t), lerp(85, 36, t), lerp(176, 67, t), lerp(.34f, 0f, t));
        }
        // the foot, darker
        if (v < .75f) {
            final float t = v / .75f;
            over(c, lerp(8, 5, t), lerp(24, 19, t), lerp(46, 44, t), lerp(0f, .17f, t));
        } else {
            final float t = (v - .75f) / .25f;
            over(c, lerp(5, 2, t), lerp(19, 9, t), lerp(44, 20, t), lerp(.17f, .80f, t));
        }
    }

    private static float lerp(float a, float b, float t) { return a + (b - a) * t; }

    private static void set(float[] c, float r, float g, float b) {
        c[0] = r;
        c[1] = g;
        c[2] = b;
    }

    private static void between(float[] c, float r0, float g0, float b0, float r1, float g1,
            float b1, float t) {
        set(c, lerp(r0, r1, t), lerp(g0, g1, t), lerp(b0, b1, t));
    }

    private static void over(float[] c, float r, float g, float b, float a) {
        set(c, lerp(c[0], r, a), lerp(c[1], g, a), lerp(c[2], b, a));
    }

    private static void recolour(float[] m, float[] c) {
        final float r = c[0], g = c[1], b = c[2];
        for (int i = 0; i < 3; i++) {
            c[i] = Math.max(0f, Math.min(255f, m[i * 3] * r + m[i * 3 + 1] * g + m[i * 3 + 2] * b));
        }
    }

    private static Bitmap spread(float[] grid, int w, int h) {
        final Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final int[] line = new int[w];
        final float[] row = new float[(GW + 1) * 3];
        final Random rnd = new Random(20261227L);
        for (int y = 0; y < h; y++) {
            final float gy = (y + .5f) / h * GH;
            final int y0 = Math.min(GH - 1, (int) gy);
            final float ty = gy - y0;
            final int a = y0 * (GW + 1) * 3, b = a + (GW + 1) * 3;
            for (int i = 0; i < row.length; i++) row[i] = lerp(grid[a + i], grid[b + i], ty);
            for (int x = 0; x < w; x++) {
                final float gx = (x + .5f) / w * GW;
                final int x0 = Math.min(GW - 1, (int) gx) * 3;
                final float tx = gx - x0 / 3;
                // one grain for the three channels, so it stays without colour
                final float grain = (rnd.nextInt() >>> 8) / (float) (1 << 24);
                line[x] = 0xFF000000 | step(lerp(row[x0], row[x0 + 3], tx) + grain) << 16
                        | step(lerp(row[x0 + 1], row[x0 + 4], tx) + grain) << 8
                        | step(lerp(row[x0 + 2], row[x0 + 5], tx) + grain);
            }
            out.setPixels(line, 0, w, 0, y, w, 1);
        }
        out.prepareToDraw();
        return out;
    }

    /** Down to a whole step: with the grain added this keeps the average exact. */
    private static int step(float v) { return v >= 255f ? 255 : v <= 0f ? 0 : (int) v; }
}
