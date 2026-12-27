package com.gammaos.secondaryhome;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

import java.util.HashMap;
import java.util.Map;

/**
 * The drawing of the GammaOS look, the same design the nano home's Control Centre draws: a page
 * is laid out in units of a 660 unit tall panel, at least 880 wide (a 4:3 panel is exactly that,
 * a narrower one grows taller instead), so every panel shape gets the same page. Text is placed
 * by its baseline. UI thread only.
 */
final class CcLook {
    static final float DESIGN_H = 660f, MIN_W = 880f, MARGIN = 30f;
    static final int LEFT = 0, CENTRE = 1, RIGHT = 2;

    private static final String ICONS = "/system/etc/nano_xmb/gammaos/icons/";

    float s = 1f;                     // pixels per unit
    float uw = MIN_W, uh = DESIGN_H;  // the page in units
    CcColour col = CcColour.read();

    private float mFontScale = 1f;
    private Canvas mC;
    private final Paint mText = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
    private final Paint mFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mIcon = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF mR = new RectF();
    private final Path mPath = new Path();
    private static final Map<String, Bitmap> sIcons = new HashMap<>();
    private final Map<Integer, PorterDuffColorFilter> mTints = new HashMap<>();

    CcLook() {
        mStroke.setStyle(Paint.Style.STROKE);
    }

    /** The system's font size, within what the pages have room for. */
    void setFontScale(float scale) {
        mFontScale = Math.max(.85f, Math.min(1.30f, scale));
    }

    void layout(int w, int h) {
        if (w <= 0 || h <= 0) return;
        s = h / DESIGN_H;
        uw = w / s;
        if (uw < MIN_W) {
            s = w / MIN_W;
            uw = MIN_W;
        }
        uh = h / s;
    }

    void begin(Canvas c) { mC = c; }

    // ---- shapes (units, colours as 0xRRGGBB) --------------------------------------------------

    void round(float x, float y, float w, float h, float r, int rgb, float a) {
        if (a <= .003f || w <= 0 || h <= 0) return;
        mFill.setShader(null);
        mFill.setColor(CcColour.argb(rgb, a));
        mR.set(x * s, y * s, (x + w) * s, (y + h) * s);
        final float rad = Math.min(r * s, Math.min(mR.width(), mR.height()) * .5f);
        mC.drawRoundRect(mR, rad, rad, mFill);
    }

    /** A ring whose outer edge is the rectangle; thick in units, at least minPx pixels. */
    void ring(float x, float y, float w, float h, float r, float thick, float minPx, int rgb, float a) {
        final float t = Math.max(minPx, thick * s);
        mStroke.setStrokeWidth(t);
        mStroke.setColor(CcColour.argb(rgb, a));
        mR.set(x * s + t * .5f, y * s + t * .5f, (x + w) * s - t * .5f, (y + h) * s - t * .5f);
        final float rad = Math.max(0f, Math.min(r * s, Math.min(w, h) * s * .5f) - t * .5f);
        mC.drawRoundRect(mR, rad, rad, mStroke);
    }

    /** A thin bar: a height in units that never gets under minPx pixels, with round ends. */
    void bar(float x, float y, float w, float h, float minPx, int rgb, float a) {
        final float hu = Math.max(minPx / s, h);
        round(x, y, w, hu, hu * .5f, rgb, a);
    }

    void hline(float x0, float x1, float y, int rgb, float a) {
        final float t = Math.max(1f, Math.round(.75f * s));
        mFill.setShader(null);
        mFill.setColor(CcColour.argb(rgb, a));
        final float py = Math.round(y * s);
        mC.drawRect(x0 * s, py, x1 * s, py + t, mFill);
    }

    /** The light over a chosen row: the accent, going out to the right, and its bar at the left. */
    void wash(float x, float y, float w, float h) {
        final float peak = (41f / 256f) * (col.contrast ? 2.2f : 1f);
        final int a = col.accent;
        mFill.setColor(0xFF000000);
        mFill.setShader(new LinearGradient(x * s, 0, (x + w) * s, 0,
                new int[] {CcColour.argb(a, peak), CcColour.argb(a, peak * 6f / 41f), CcColour.argb(a, 0)},
                new float[] {0f, .86f, 1f}, Shader.TileMode.CLAMP));
        mC.drawRect(x * s, y * s, (x + w) * s, (y + h) * s, mFill);
        mFill.setShader(null);
        mFill.setColor(CcColour.argb(a, 1f));
        final float bw = Math.max(2f, 2.5f * s), top = (y + 8) * s;
        mC.drawRect(x * s, top, x * s + bw, top + Math.max(2f, (h - 18) * s), mFill);
    }

    /** The whole panel dimmed behind a sheet. */
    void dim(float a) {
        mC.drawColor(CcColour.argb(CcColour.SHADE, a));
    }

    void bolt(float x, float y, float w, float h, int rgb, float a) {
        mPath.rewind();
        mPath.moveTo((x + .62f * w) * s, y * s);
        mPath.lineTo((x + .18f * w) * s, (y + .56f * h) * s);
        mPath.lineTo((x + .48f * w) * s, (y + .56f * h) * s);
        mPath.lineTo((x + .38f * w) * s, (y + h) * s);
        mPath.lineTo((x + .82f * w) * s, (y + .44f * h) * s);
        mPath.lineTo((x + .52f * w) * s, (y + .44f * h) * s);
        mPath.close();
        mFill.setShader(null);
        mFill.setColor(CcColour.argb(rgb, a));
        mC.drawPath(mPath, mFill);
    }

    // ---- icons: white marks on nothing, tinted --------------------------------------------------

    /** The mark by its file name, null when the image does not have it. */
    static Bitmap iconBitmap(String name) {
        synchronized (sIcons) {
            if (sIcons.containsKey(name)) return sIcons.get(name);
            Bitmap b = BitmapFactory.decodeFile(ICONS + name + ".png");
            if (b != null) b.setHasMipMap(true);
            sIcons.put(name, b);
            return b;
        }
    }

    /** False when there is no such icon (the caller then closes the gap). */
    boolean icon(String name, float x, float y, float size, int rgb, float a) {
        return icon(name, x, y, size, rgb, a, 0f);
    }

    boolean icon(String name, float x, float y, float size, int rgb, float a, float degrees) {
        final Bitmap b = iconBitmap(name);
        if (b == null) return false;
        PorterDuffColorFilter f = mTints.get(rgb);
        if (f == null) {
            f = new PorterDuffColorFilter(0xFF000000 | rgb, PorterDuff.Mode.SRC_IN);
            mTints.put(rgb, f);
        }
        mIcon.setColorFilter(f);
        mIcon.setAlpha(Math.round(255 * a));
        mR.set(x * s, y * s, (x + size) * s, (y + size) * s);
        if (degrees != 0f) {
            mC.save();
            mC.rotate(degrees, mR.centerX(), mR.centerY());
        }
        mC.drawBitmap(b, null, mR, mIcon);
        if (degrees != 0f) mC.restore();
        return true;
    }

    /** A picture in its own colours (an app's icon). */
    void picture(Bitmap b, float x, float y, float size, float a) {
        mIcon.setColorFilter(null);
        mIcon.setAlpha(Math.round(255 * a));
        mR.set(x * s, y * s, (x + size) * s, (y + size) * s);
        mC.drawBitmap(b, null, mR, mIcon);
    }

    void clip(float x0, float y0, float x1, float y1) {
        mC.save();
        mC.clipRect(x0 * s, y0 * s, x1 * s, y1 * s);
    }

    void unclip() { mC.restore(); }

    // ---- text -----------------------------------------------------------------------------------

    private void pen(float size, int weight, float tracking) {
        final Typeface f = CcText.face(weight, col);
        if (mText.getTypeface() != f) mText.setTypeface(f);
        mText.setTextSize(size * s * mFontScale);
        mText.setLetterSpacing(tracking > 0 ? tracking / (size * mFontScale) : 0f);
    }

    float textW(String t, float size, int weight) {
        if (t == null || t.isEmpty()) return 0f;
        pen(size, weight, 0f);
        return mText.measureText(t) / s;
    }

    float text(String t, float x, float base, float size, int weight, int rgb, float a) {
        return text(t, x, base, size, weight, rgb, a, LEFT, 0f);
    }

    /** Returns the width drawn, in units. A text wider than maxW (when it is set) ends in "...". */
    float text(String t, float x, float base, float size, int weight, int rgb, float a, int align,
            float maxW) {
        if (t == null || t.isEmpty() || a <= .003f) return 0f;
        pen(size, weight, 0f);
        return put(t, x, base, rgb, a, align, maxW);
    }

    /** A caption in capitals, spaced apart; the width returned has the last space in it. */
    float caps(String shown, float x, float base, float size, int rgb, float a, float tracking,
            float maxW) {
        if (shown == null || shown.isEmpty()) return 0f;
        final boolean spaced = CcText.spaced(shown);
        pen(size, CcText.SEMIBOLD, spaced ? tracking : 0f);
        // the space is set half on each side of a letter: the first letter starts at x
        return put(shown, spaced ? x - tracking * .5f : x, base, rgb, a, LEFT, maxW);
    }

    private float put(String t, float x, float base, int rgb, float a, int align, float maxW) {
        float w = mText.measureText(t);
        if (maxW > 0f && w > maxW * s) {
            t = shorten(t, maxW * s);
            w = mText.measureText(t);
        }
        final float px = align == CENTRE ? x * s - w * .5f : align == RIGHT ? x * s - w : x * s;
        final float py = base * s;
        if (col.contrast) {
            // High Contrast: pure white or black, with an edge in the opposite
            final float lum = (.2126f * ((rgb >> 16) & 255) + .7152f * ((rgb >> 8) & 255)
                    + .0722f * (rgb & 255)) / 255f;
            final boolean light = lum >= .6f;
            a = a >= .5f ? 1f : a * 2f;
            mText.setStyle(Paint.Style.STROKE);
            mText.setStrokeJoin(Paint.Join.ROUND);
            mText.setStrokeWidth(2f * Math.max(1.5f, mText.getTextSize() * .07f));
            mText.setColor(CcColour.argb(light ? CcColour.BLACK : CcColour.WHITE, a));
            mC.drawText(t, px, py, mText);
            mText.setStyle(Paint.Style.FILL);
            rgb = light ? CcColour.WHITE : CcColour.BLACK;
        }
        mText.setColor(CcColour.argb(rgb, a));
        mC.drawText(t, px, py, mText);
        return w / s;
    }

    /** The longest start of t that fits with "..." after it, never cutting a character in two. */
    private String shorten(String t, float maxPx) {
        final int n = t.codePointCount(0, t.length());
        int lo = 0, hi = n;
        String best = "...";
        while (lo <= hi) {
            final int mid = (lo + hi) >>> 1;
            int end = t.offsetByCodePoints(0, mid);
            while (end > 0 && t.charAt(end - 1) == ' ') end--;
            final String c = t.substring(0, end) + "...";
            if (mText.measureText(c) <= maxPx) {
                best = c;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return best;
    }

    // ---- what every page has ----------------------------------------------------------------------

    /** The brand at the left of the header: it never changes, so it goes in a page's fixed layer. */
    void brand() {
        float x = MARGIN;
        if (icon("gamma", x, 20, 24, CcColour.INK, 1f)) x += 31;
        x += text("GammaOS", x, 38, 16, CcText.SEMIBOLD, CcColour.INK, 1f) + 8;
        text(CcText.tr("Control Centre"), x, 38, 15, CcText.REGULAR, col.muted, 1f);
    }

    /**
     * The charge and the clock at the right of the header. Charging and full on the cable draw
     * the frame, the nub and the fill in green with a bolt over them; any other state is the idle
     * look. The clock keeps its place whether the cable is in or not.
     */
    void status(CcState st) {
        float x = uw - MARGIN;
        x -= text(st.battPct + "%", x, 38, 14.5f, CcText.MEDIUM, CcColour.INK, 1f, RIGHT, 0f) + 8;
        final boolean charging = st.charging;
        final float bw = 26, bh = 13, by = 38 - 12;
        x -= bw + 3;
        final int frame = charging ? CcColour.CHARGE : CcColour.INK;
        ring(x, by, bw, bh, 3.2f, 1.5f, 1f, frame, 1f);
        round(x + bw + 1, by + bh * .3f, 2.2f, bh * .4f, 1, frame, 1f);
        final float level = Math.max(0f, Math.min(1f, st.battPct / 100f));
        if (level > .01f) {
            round(x + 3, by + 3, Math.max(2f, (bw - 6) * level), bh - 6, 1,
                    charging ? CcColour.CHARGE : col.accent, 1f);
        }
        if (charging) {
            // a bolt across the battery, its dark edge first so it reads on the fill
            final float h = 15, w = h * .62f, cx = x + bw * .5f, cy = by + bh * .5f, e = 1.6f;
            bolt(cx - w * .5f - e * .7f, cy - h * .5f - e, w + e * 1.4f, h + 2 * e, CcColour.SHADE, 1f);
            bolt(cx - w * .5f, cy - h * .5f, w, h, CcColour.INK, 1f);
        }
        x -= 12;
        text(st.clock, x, 38, 14.5f, CcText.MEDIUM, CcColour.INK, 1f, RIGHT, 0f);
    }

    /**
     * The caption and title of a page and the line under them. kicker and kind are already in
     * the console's language and in capitals; maxRight is where the title has to end.
     */
    void title(String kicker, String kind, String title, float maxRight) {
        float x = MARGIN;
        x += caps(kicker, x, 84, 12.5f, col.muted, 1f, 2f, 0f);
        if (!kind.isEmpty()) {
            text("•", x + 7, 84, 12.5f, CcText.SEMIBOLD, col.muted, .6f);
            caps(kind, x + 22, 84, 12.5f, col.muted, .75f, 2f, 0f);
        }
        text(title, MARGIN, 117, 28, CcText.REGULAR, CcColour.INK, 1f, LEFT, maxRight - MARGIN);
        hline(MARGIN, uw - MARGIN, 134, col.muted, .2f);
    }

    /** One hint of the bottom row, a key cap and what it does; returns where the next one goes. */
    float hint(float x, String key, String what) {
        final float kw = textW(key, 11, CcText.SEMIBOLD) + 16;
        ring(x, 612 - 15, kw, 21, 7, 1.3f, 1f, col.muted, 1f);
        text(key, x + kw * .5f, 612, 11, CcText.SEMIBOLD, CcColour.INK, 1f, CENTRE, 0f);
        x += kw + 8;
        return x + text(what, x, 612, 13, CcText.REGULAR, col.muted, 1f) + 22;
    }

    /** The line at the foot of a page. */
    void foot(String t) {
        text(t, MARGIN, 612, 13, CcText.REGULAR, col.muted, 1f, LEFT, uw - 2 * MARGIN);
    }

    /** A sheet over the dimmed page: its fill, its edge and its caption. */
    void sheet(float x, float y, float w, float h, String capsTitle) {
        dim(.66f);
        round(x, y, w, h, 20, CcColour.SHEET, 1f);
        ring(x, y, w, h, 20, 1.2f, 1f, col.accent, .35f);
        caps(capsTitle, x + 24, y + 38, 12.5f, col.muted, 1f, 2f, w - 48);
    }

    /** One row of the options and buttons pages. */
    void row(int i, String icon, String label, String desc, String value, boolean on, boolean pressed) {
        final float x = ROW_X, y = ROW_Y + i * ROW_H, w = rowW(), right = x + w - 12;
        if (pressed) round(x, y + 3, w, ROW_H - 6, 12, CcColour.WHITE, .08f);
        final int c = on ? col.accent : col.muted;
        icon(icon, x + 12, y + (ROW_H - 24) * .5f, 24, c, 1f);
        final float vw = text(value, right, y + 37, 15, CcText.MEDIUM, c, 1f, RIGHT, w * .5f);
        final float max = w - 24 - 48 - 16 - vw;
        text(label, x + 50, y + 27, 17, CcText.REGULAR, CcColour.INK, 1f, LEFT, max);
        text(desc, x + 50, y + 46, 12.5f, CcText.REGULAR, col.muted, 1f, LEFT, max);
        hline(x + 12, right, y + ROW_H, col.muted, .16f);
    }

    static final float ROW_X = MARGIN - 12, ROW_Y = 148, ROW_H = 62;

    float rowW() { return uw - 2 * MARGIN + 24; }

    /** The row under a point (units), or -1. */
    int rowAt(float x, float y, int count) {
        if (x < ROW_X || x > ROW_X + rowW() || y < ROW_Y) return -1;
        final int i = (int) ((y - ROW_Y) / ROW_H);
        return i < count ? i : -1;
    }

    float units(float px) { return px / s; }

    /**
     * Everything of the look a drawing depends on: the scale, the font size, the colours, the
     * reading options and the language. A fixed layer made under another value is made again.
     */
    long sig() {
        long h = 0x9E3779B97F4A7C15L;
        h = mix(h, Float.floatToIntBits(s));
        h = mix(h, Float.floatToIntBits(uw));
        h = mix(h, Float.floatToIntBits(uh));
        h = mix(h, Float.floatToIntBits(mFontScale));
        h = mix(h, col.accent);
        for (float m : col.matrix) h = mix(h, Float.floatToIntBits(m));
        h = mix(h, (col.contrast ? 1 : 0) | (col.bold ? 2 : 0) | (col.reduceMotion ? 4 : 0) | (col.font << 3));
        return mix(h, CcText.code());
    }

    /** One step of the 64 bit hash the pages build their signatures with. */
    static long mix(long h, long v) {
        h ^= v + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2);
        return h * 0xBF58476D1CE4E5B9L;
    }

    static long mix(long h, String v) {
        return mix(h, v == null ? 0x5bd1e995L : v.hashCode() * 31L + v.length());
    }
}
