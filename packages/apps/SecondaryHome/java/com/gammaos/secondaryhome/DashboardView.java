package com.gammaos.secondaryhome;

import android.content.Context;
import android.os.SystemClock;
import android.view.MotionEvent;

import java.util.Locale;

/**
 * The first page: whose screens these are and the way out of the app, the controls as tiles that
 * say their state in words, six readings of the system, the brightness and volume sliders, and
 * what the Control Centre button does. The home's NanoControlCenter.cpp (renderCcPass, ccOnTap,
 * ccApplySlider) in the same units, so both draw the same page.
 */
final class DashboardView extends CcPage {
    private static final int A_SLEEP = 0, A_PERF = 1, A_SPLIT = 2, A_SHADER = 3, A_EQ = 4,
            A_MOUSE = 5, A_SHOT = 6, A_WIFI = 7, A_FAN = 8, A_OVERDRIVE = 9, A_BFI = 10;
    private static final float MARGIN = CcLook.MARGIN;
    private static final float TILE_Y = 172, TILE_H = 64, TILE_GAP = 10;
    private static final float PILL_Y = 80, PILL_H = 40, PILL_EXIT_W = 132, PILL_BACK_W = 156;
    private static final long HOLD_MS = 500;
    private static final long VOLUME_EVERY_MS = 90;
    private static final int PRESS_EXIT = 100, PRESS_BACK = 101;

    private static final String[] GAUGE_LABEL = {"CPU", "GPU", "SoC", "GPU temp", "Power", "Memory"};
    private static final String[] GAUGE_UNIT = {"GHz", "MHz", "C", "C", "W", "GB"};
    private static final String[] SLIDER_CAP = {"Top screen", "Bottom screen", "Volume", "Top volume", "Bottom volume"};
    private static final String[] SLIDER_ICON = {"sun", "sun", "sound", "sound", "sound"};
    private static final String[] HOW = {"%s", "2x %s", "HOLD %s"};

    /** The tiles in the order shown; the console's own ones (fan, overdrive, strobe) are asked once. */
    private final int[] mTiles;
    private final float[] mR = new float[4];

    private float mDownX, mDownY;
    private int mSlider = -1;
    private int mHoldTile = -1;
    private boolean mHoldFired;
    private int mVolLastSet = -1;
    private long mVolLastSetMs;
    private int mMapLastBot = -1, mMapLastTop = -1;
    private long mMapLastSetMs;

    private final Runnable mHold = this::onHold;

    DashboardView(Context ctx, Host host) {
        super(ctx, host, "cc-dashboard");
        final boolean od = CcState.hasOverdrive(), bfi = CcState.hasBfi();
        mTiles = new int[8 + (od ? 1 : 0) + (bfi ? 1 : 0)];
        final int[] first = {A_SLEEP, A_PERF, A_SPLIT, A_SHADER, A_EQ,
                CcState.fanTile() ? A_FAN : A_MOUSE, A_SHOT, A_WIFI};
        System.arraycopy(first, 0, mTiles, 0, 8);
        int n = 8;
        if (od) mTiles[n++] = A_OVERDRIVE;
        if (bfi) mTiles[n] = A_BFI;
    }

    // ------------------------------------------------------------------ geometry (units)

    private void tileRect(int i, float[] r) {
        final int cols = (mTiles.length + 1) / 2;
        final float w = (mLook.uw - 2 * MARGIN - (cols - 1) * TILE_GAP) / cols;
        r[0] = MARGIN + (i % cols) * (w + TILE_GAP);
        r[1] = TILE_Y + (i / cols) * (TILE_H + TILE_GAP);
        r[2] = w;
        r[3] = TILE_H;
    }

    private int tileAt(float x, float y) {
        for (int i = 0; i < mTiles.length; i++) {
            tileRect(i, mR);
            if (x >= mR[0] && x <= mR[0] + mR[2] && y >= mR[1] && y <= mR[1] + mR[3]) return i;
        }
        return -1;
    }

    /** 0 the exit pill at the right margin, 1 the way back to the app to its left. */
    private float pillX(int which) {
        final float exitX = mLook.uw - MARGIN - PILL_EXIT_W;
        return which == 0 ? exitX : exitX - 10 - PILL_BACK_W;
    }

    private static float pillW(int which) {
        return which == 0 ? PILL_EXIT_W : PILL_BACK_W;
    }

    private boolean pillHit(int which, float x, float y) {
        final float px = pillX(which);
        return x >= px && x <= px + pillW(which) && y >= PILL_Y - 6 && y <= PILL_Y + PILL_H + 6;
    }

    /**
     * A slider: 0 top brightness, 1 bottom brightness, 2 volume, and with a volume per screen 3
     * the top screen's and 4 the bottom screen's (the brightness pair then has a row of its own).
     * g: where its icon goes, its track's two ends, the track's middle. False: not shown.
     */
    private boolean slider(int i, boolean multi, float[] g) {
        final float gap = 30, usable = mLook.uw - 2 * MARGIN;
        final int cols, col;
        final float cy;
        if (!multi) {
            if (i > 2) return false;
            cols = 3;
            col = i;
            cy = 478;
        } else if (i < 2) {
            cols = 2;
            col = i;
            cy = 454;
        } else {
            cols = 3;
            col = i - 2;
            cy = 510;
        }
        final float cw = (usable - (cols - 1) * gap) / cols;
        g[0] = MARGIN + col * (cw + gap);
        g[1] = g[0] + 34;
        g[2] = g[0] + cw - 10;
        g[3] = cy;
        return true;
    }

    private int sliderAt(float x, float y) {
        final boolean multi = mHost.state().multiVol;
        for (int i = 0; i < 5; i++) {
            if (!slider(i, multi, mR)) continue;
            if (x >= mR[0] - 4 && x <= mR[2] + 16 && y >= mR[3] - 32 && y <= mR[3] + 24) return i;
        }
        return -1;
    }

    // ------------------------------------------------------------------ what a tile shows

    /** A tile's state as a number, for the signature. */
    private int stateCode(int act) {
        final CcState st = mHost.state();
        switch (act) {
            case A_SLEEP: return mHost.sleeping() ? 1 : 0;
            case A_PERF: return CcState.perfState();
            case A_SPLIT: return CcState.splitOn() ? 1 : 0;
            case A_SHADER: return CcState.shaderIndex();
            case A_EQ: return CcState.propOn(CcState.PROP_EQ) ? 1 : 0;
            case A_MOUSE: return CcState.propOn(CcState.PROP_MOUSE) ? 1 : 0;
            case A_FAN: return CcState.fanIndex();
            case A_WIFI: return st.wifiOn ? 1 : 0;
            case A_OVERDRIVE: return CcState.overdriveOn() ? 1 : 0;
            case A_BFI: return CcState.bfiOn() ? CcState.bfiLevel() : 0;
            default: return 0;
        }
    }

    private String mIcon, mLabel, mValue;
    private boolean mOn;

    /** Fills mIcon, mLabel, mValue (English) and mOn for a tile. */
    private void info(int act) {
        final int s = stateCode(act);
        switch (act) {
            case A_SLEEP:
                set("sleep", "Sleep screen", s == 1 ? "Asleep" : "Tap to sleep", s == 1);
                break;
            case A_PERF:
                set("speed", "Performance", s == 2 ? "Max" : s == 1 ? "Powersave" : "Stock", s > 0);
                break;
            case A_SPLIT:
                set("split", "Split bright", s == 1 ? "Per screen" : "Linked", s == 1);
                break;
            case A_SHADER:
                set("display", "Shader", s > 0 ? CcState.SHADER_LABEL[s] : "Off", s > 0);
                break;
            case A_EQ:
                set("eq", "Gamma EQ", s == 1 ? "On" : "Off", s == 1);
                break;
            case A_MOUSE:
                set("mouse", "Mouse", s == 1 ? "On" : "Off", s == 1);
                break;
            case A_FAN:
                // "off" is the last mode: the tile is unlit only then
                set("fan", "Fan", s == 3 ? "Off" : CcState.FAN_LABEL[s], s != 3);
                break;
            case A_SHOT:
                set("camera", "Screenshot", "Top screen", false);
                break;
            case A_WIFI:
                set("wifi", "Wi-Fi", s == 1 ? "On" : "Off", s == 1);
                break;
            case A_OVERDRIVE:
                set("overdrive", "Overdrive", s == 1 ? "On" : "Off", s == 1);
                break;
            case A_BFI:
                set("bfi", "BFI", s > 0 ? s + "%" : "Off", s > 0);
                break;
            default:
                set("settings", "", "", false);
                break;
        }
    }

    private void set(String icon, String label, String value, boolean on) {
        mIcon = icon;
        mLabel = label;
        mValue = value;
        mOn = on;
    }

    // ------------------------------------------------------------------ drawing

    @Override
    protected long fixedSig() {
        final CcState st = mHost.state();
        long h = st.ctx.sig();
        for (int act : mTiles) h = mix(h, act * 131L + stateCode(act));
        h = mix(h, st.multiVol ? 1 : 0);
        h = mix(h, CcButtons.code());
        for (int g = 0; g < 3; g++) h = mix(h, CcButtons.actIndex(g));
        return h;
    }

    @Override
    protected void drawFixed() {
        final CcLook l = mLook;
        final CcState st = mHost.state();
        final CcState.Ctx c = st.ctx;
        final int acc = l.col.accent, mut = l.col.muted;
        l.brand();

        // ---- whose screens these are, and the way out of the app ----
        final float maxRight = c.pills ? pillX(c.back ? 1 : 0) - 16 : l.uw - MARGIN;
        l.title(CcText.caps(c.kicker), c.title.isEmpty() ? "" : CcText.caps(c.kind),
                c.title.isEmpty() ? CcText.tr("Control Centre") : c.title, maxRight);
        if (c.pills) {
            float px = pillX(0);
            l.round(px, PILL_Y, PILL_EXIT_W, PILL_H, PILL_H * .5f, CcColour.WHITE, .075f);
            l.icon("exit", px + 16, PILL_Y + 10, 20, acc, 1f);
            l.text(CcText.tr(c.exitLabel), px + 45, PILL_Y + 25.5f, 15, CcText.MEDIUM, CcColour.INK, 1f,
                    CcLook.LEFT, PILL_EXIT_W - 56);
            if (c.back) {   // the white pill: back to the app this was called over
                px = pillX(1);
                l.round(px, PILL_Y, PILL_BACK_W, PILL_H, PILL_H * .5f, CcColour.INK, 1f);
                l.icon("play", px + 16, PILL_Y + 10, 20, CcColour.BTN_INK, 1f);
                l.text(CcText.tr("Back to app"), px + 45, PILL_Y + 25.5f, 15, CcText.SEMIBOLD,
                        CcColour.BTN_INK, 1f, CcLook.LEFT, PILL_BACK_W - 56);
            }
        }

        // ---- the controls: each tile says its state in words; a lit one takes the accent ----
        l.caps(CcText.caps("Controls"), MARGIN, 160, 12.5f, mut, 1f, 2f, 0f);
        for (int i = 0; i < mTiles.length; i++) {
            tileRect(i, mR);
            final float x = mR[0], y = mR[1], w = mR[2], h = mR[3];
            info(mTiles[i]);
            if (mOn) {
                l.round(x, y, w, h, 15, acc, .15f);
                l.ring(x, y, w, h, 15, 1.2f, 1f, acc, .55f);
            } else {
                l.round(x, y, w, h, 15, CcColour.WHITE, .055f);
            }
            l.icon(mIcon, x + 13, y + (h - 24) * .5f, 24, mOn ? acc : mut, 1f);
            l.text(CcText.trAt("Tile", mLabel), x + 47, y + 28, 14.5f, CcText.MEDIUM, CcColour.INK, 1f,
                    CcLook.LEFT, w - 54);
            l.text(CcText.trAt("Tile", mValue), x + 47, y + 47, 12.5f, CcText.REGULAR, mOn ? acc : mut, 1f,
                    CcLook.LEFT, w - 54);
        }

        // ---- the system: six readings, each a number over a thin bar ----
        l.caps(CcText.caps("System"), MARGIN, 340, 12.5f, mut, 1f, 2f, 0f);
        final float gw = gaugeW(), bar = barH();
        for (int k = 0; k < 6; k++) {
            final float x = MARGIN + k * (gw + 22);
            l.caps(CcText.caps(GAUGE_LABEL[k]), x, 366, 11.5f, mut, 1f, 1.6f, gw);
            l.round(x, 403, gw, bar, bar * .5f, mut, .18f);
        }

        // ---- the sliders: the two screens' brightness and the volume ----
        final float th = trackH();
        for (int i = 0; i < 5; i++) {
            if (!slider(i, st.multiVol, mR)) continue;
            final float cellX = mR[0], x0 = mR[1], x1 = mR[2], cy = mR[3];
            l.icon(SLIDER_ICON[i], cellX, cy - 11, 22, mut, 1f);
            // the caption leaves room for the percentage at the right of the track
            l.caps(CcText.caps(SLIDER_CAP[i]), x0, cy - 15, 11.5f, mut, 1f, 1.6f, Math.max(0f, x1 - x0 - 44));
            l.round(x0, cy - th * .5f, x1 - x0, th, th * .5f, mut, .2f);
        }

        // ---- what the button does ----
        float hx = MARGIN;
        final int code = CcButtons.code();
        if (code > 0) {
            final String name = CcText.upper(CcButtons.name(code));
            for (int want = 0; want <= 1; want++) {   // 0 the Control Centre, 1 the menu
                final int act = want == 0 ? CcButtons.ACT_CC : CcButtons.ACT_MENU;
                for (int g = 0; g < 3; g++) {
                    if (CcButtons.actIndex(g) != act) continue;
                    hx = l.hint(hx, CcText.trf(HOW[g], name), CcText.tr(want == 0 ? "Show or hide" : "Menu"));
                    break;
                }
            }
        }
        hx = l.hint(hx, CcText.tr("HOLD BACK"), CcText.tr("Exit app"));
        final float room = l.uw - MARGIN - hx;
        if (room > 40) {
            l.text(CcText.tr("Swipe for apps and options"), l.uw - MARGIN, 612, 13, CcText.REGULAR, mut, 1f,
                    CcLook.RIGHT, room);
        }
    }

    private float gaugeW() {
        return (mLook.uw - 2 * MARGIN - 5 * 22) / 6f;
    }

    private float barH() {
        return Math.max(2f / mLook.s, 3f);
    }

    private float trackH() {
        return Math.max(3f / mLook.s, 4f);
    }

    @Override
    protected long liveSig() {
        final CcState st = mHost.state();
        long h = mix(31, st.battPct * 7L + st.battState);
        h = mix(h, st.clock);
        h = mix(h, st.cpuMhz * 65536L + st.cpuMaxMhz);
        h = mix(h, st.gpuMhz * 65536L + st.gpuMaxMhz);
        h = mix(h, st.socTempC * 1024L + st.gpuTempC);
        h = mix(h, Math.round(st.watts * 10));
        h = mix(h, st.ramUsedMb / 100 * 65536L + st.ramTotalMb);
        h = mix(h, ((long) st.briTop << 32) | st.briTopMax);
        h = mix(h, ((long) st.briBot << 32) | st.briBotMax);
        h = mix(h, st.volCur * 1000000L + st.volTop * 10000L + st.volBot * 100L + st.volMax);
        h = mix(h, mSlider * 1000L + mPress);
        return h;
    }

    @Override
    protected void drawLive() {
        final CcLook l = mLook;
        final CcState st = mHost.state();
        final int acc = l.col.accent, mut = l.col.muted;
        l.status(st);

        // a pressed tile or pill answers at once: a wash that fades once the finger lifts
        final float pa = pressAlpha();
        if (pa > 0f) {
            final float a = .11f * pa;
            if (mPress >= PRESS_EXIT) {
                final int which = mPress - PRESS_EXIT;
                final boolean white = which == 1;
                l.round(pillX(which), PILL_Y, pillW(which), PILL_H, PILL_H * .5f,
                        white ? CcColour.BLACK : CcColour.WHITE, white ? a * 1.6f : a);
            } else if (mPress < mTiles.length) {
                tileRect(mPress, mR);
                l.round(mR[0], mR[1], mR[2], mR[3], 15, CcColour.WHITE, a);
            }
        }

        // ---- the readings ----
        final float gw = gaugeW(), bar = barH();
        final float[] frac = {
                st.cpuMaxMhz > 0 ? (float) st.cpuMhz / st.cpuMaxMhz : 0f,
                st.gpuMaxMhz > 0 ? (float) st.gpuMhz / st.gpuMaxMhz : 0f,
                st.socTempC / 100f, st.gpuTempC / 100f,
                st.watts / 15f,
                st.ramTotalMb > 0 ? (float) st.ramUsedMb / st.ramTotalMb : 0f,
        };
        for (int k = 0; k < 6; k++) {
            final float x = MARGIN + k * (gw + 22);
            final String v;
            switch (k) {
                case 0: v = String.format(Locale.ROOT, "%.2f", st.cpuMhz / 1000f); break;
                case 1: v = Integer.toString(st.gpuMhz); break;
                case 2: v = st.socTempC + "°"; break;
                case 3: v = st.gpuTempC + "°"; break;
                case 4: v = String.format(Locale.ROOT, "%.1f", st.watts); break;
                default: v = String.format(Locale.ROOT, "%.1f", st.ramUsedMb / 1024f); break;
            }
            final float vw = l.text(v, x, 394, 22, CcText.REGULAR, CcColour.INK, 1f);
            l.text(GAUGE_UNIT[k], x + vw + 5, 394, 12.5f, CcText.REGULAR, mut, 1f);
            final float f = clamp01(frac[k]);
            // a chip past 80 degrees reads warm instead of in the accent
            final boolean hot = (k == 2 || k == 3) && f >= .80f;
            if (f > .004f) l.round(x, 403, Math.max(bar, gw * f), bar, bar * .5f, hot ? CcColour.HOT : acc, 1f);
        }

        // ---- the sliders' values ----
        final int vmin = st.volMin, vmax = st.volMax > st.volMin ? st.volMax : 15;
        final float vr = Math.max(1f, vmax - vmin);
        final int master = st.multiVol ? Math.max(st.volTop, st.volBot) : st.volCur;
        final float[] val = {
                st.briTopMax > 0 ? (float) st.briTop / st.briTopMax : 0f,
                st.briBotMax > 0 ? (float) st.briBot / st.briBotMax : 0f,
                (master - vmin) / vr, (st.volTop - vmin) / vr, (st.volBot - vmin) / vr,
        };
        final float th = trackH();
        for (int i = 0; i < 5; i++) {
            if (!slider(i, st.multiVol, mR)) continue;
            final float x0 = mR[1], x1 = mR[2], cy = mR[3];
            final float f = clamp01(val[i]);
            l.text(Math.round(f * 100f) + "%", x1, cy - 15, 11.5f, CcText.SEMIBOLD, mut, 1f, CcLook.RIGHT, 0f);
            if (f > .004f) l.round(x0, cy - th * .5f, (x1 - x0) * f, th, th * .5f, acc, 1f);
            final float r = mSlider == i ? 11.5f : 9f, tx = x0 + (x1 - x0) * f;
            l.round(tx - r, cy - r + 1.5f, 2 * r, 2 * r, r, CcColour.BLACK, .30f);
            l.round(tx - r, cy - r, 2 * r, 2 * r, r, CcColour.INK, 1f);
        }
    }

    private static float clamp01(float f) {
        return f < 0f ? 0f : (f > 1f ? 1f : f);
    }

    // ------------------------------------------------------------------ touch

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        final float x = ux(e), y = uy(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                mDownX = x;
                mDownY = y;
                mHoldFired = false;
                mHoldTile = -1;
                mSlider = sliderAt(x, y);
                if (mSlider >= 0) {
                    // a grabbed slider follows the finger along its track: never a page swipe
                    getParent().requestDisallowInterceptTouchEvent(true);
                    mHost.state().heldSlider = mSlider;
                    if (mSlider <= 1 && !CcState.splitOn()) CcState.clearBottomLevel();
                    apply(mSlider, x);
                    return true;
                }
                final int t = tileAt(x, y);
                final CcState.Ctx c = mHost.state().ctx;
                if (t >= 0) {
                    pressDown(t);
                    if (mTiles[t] == A_SHADER || mTiles[t] == A_FAN) {
                        mHoldTile = t;
                        postDelayed(mHold, HOLD_MS);
                    }
                } else if (c.pills && pillHit(0, x, y)) {
                    pressDown(PRESS_EXIT);
                } else if (c.pills && c.back && pillHit(1, x, y)) {
                    pressDown(PRESS_BACK);
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (mSlider >= 0) {
                    apply(mSlider, x);
                } else if (moved(x - mDownX, y - mDownY)) {
                    cancelHold();
                    pressCancel();
                }
                return true;
            case MotionEvent.ACTION_UP: {
                cancelHold();
                if (mSlider >= 0) {
                    release();
                } else {
                    if (!mHoldFired && !moved(x - mDownX, y - mDownY)) tap(mDownX, mDownY);
                    pressUp();
                }
                mHoldFired = false;
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                cancelHold();
                if (mSlider >= 0) release();
                pressCancel();
                mHoldFired = false;
                return true;
            default:
                return true;
        }
    }

    private void onHold() {
        if (mHoldTile < 0 || mHost.sleeping()) return;
        final int act = mTiles[mHoldTile];
        mHoldTile = -1;
        mHoldFired = true;
        pressCancel();
        mHost.openPicker(act == A_FAN ? 2 : 1);
    }

    private void cancelHold() {
        mHoldTile = -1;
        removeCallbacks(mHold);
    }

    /** The finger left a slider: the last volume goes out, a brightness is kept over sleep and wake. */
    private void release() {
        final CcState st = mHost.state();
        if (mSlider >= 2) {
            if (st.multiVol) setMap(st.volBot, st.volTop);
            else if (st.volCur != mVolLastSet) sendVolume(st.volCur);
        } else if (mSlider >= 0) {
            st.persistBrightness(mSlider);
        }
        mSlider = -1;
        st.heldSlider = -1;
        invalidate();
    }

    /**
     * A slider's value from the finger's x. Brightness goes straight to the backlight node, so a
     * drag follows smoothly; volume shows at once but is sent at most every 90 ms.
     */
    private void apply(int i, float x) {
        final CcState st = mHost.state();
        if (!slider(i, st.multiVol, mR) || mR[2] <= mR[1]) return;
        final float frac = clamp01((x - mR[1]) / (mR[2] - mR[1]));
        if (i <= 1) {
            // split brightness off: one slider drives both panels
            final boolean split = CcState.splitOn();
            if (i == 0 || !split) {
                final int v = Math.max(4, Math.round(frac * st.briTopMax));
                if (v != st.briTop) {
                    CcState.writeInt(st.blBri(false), v);
                    st.briTop = v;
                }
            }
            if (i == 1 || !split) {
                final int v = Math.max(4, Math.round(frac * st.briBotMax));
                if (v != st.briBot) {
                    CcState.writeInt(st.blBri(true), v);
                    st.briBot = v;
                    mHost.brightnessMoved(v);
                }
            }
            invalidate();
            return;
        }
        final int v = CcState.clamp(st.volMin + Math.round(frac * (st.volMax - st.volMin)), st.volMin, st.volMax);
        final long now = SystemClock.uptimeMillis();
        if (!st.multiVol) {
            if (i == 2) {
                st.volCur = v;
                st.volTop = v;
                st.volBot = v;
                if (v != mVolLastSet && now - mVolLastSetMs >= VOLUME_EVERY_MS) sendVolume(v);
            }
            invalidate();
            return;
        }
        if (i == 2) {
            st.volTop = v;
            st.volBot = v;
            st.volCur = v;
        } else if (i == 3) {
            st.volTop = v;
            st.volCur = Math.max(v, st.volBot);
        } else {
            st.volBot = v;
            st.volCur = Math.max(v, st.volTop);
        }
        if (now - mMapLastSetMs >= VOLUME_EVERY_MS && (st.volBot != mMapLastBot || st.volTop != mMapLastTop)) {
            setMap(st.volBot, st.volTop);
        }
        invalidate();
    }

    private void sendVolume(int v) {
        mHost.state().setMasterVolume(v);
        mVolLastSet = v;
        mVolLastSetMs = SystemClock.uptimeMillis();
    }

    private void setMap(int bot, int top) {
        mHost.state().setDisplayVolumeMap(bot, top);
        mMapLastBot = bot;
        mMapLastTop = top;
        mMapLastSetMs = SystemClock.uptimeMillis();
    }

    private void tap(float x, float y) {
        final CcState st = mHost.state();
        final CcState.Ctx c = st.ctx;
        if (c.pills && pillHit(0, x, y)) {
            mHost.exitApp();
            return;
        }
        if (c.pills && c.back && pillHit(1, x, y)) {
            mHost.backToApp();
            return;
        }
        final int t = tileAt(x, y);
        if (t < 0) return;
        switch (mTiles[t]) {
            case A_SLEEP: mHost.toggleSleep(); break;
            case A_PERF: CcState.cyclePerf(); break;
            case A_SPLIT: CcState.toggleSplit(); break;
            // a tap toggles the last chosen shader; holding the tile picks another one
            case A_SHADER: CcState.toggleProp(CcState.PROP_SHADER); break;
            case A_EQ: CcState.toggleProp(CcState.PROP_EQ); break;
            case A_MOUSE: CcState.toggleProp(CcState.PROP_MOUSE); break;
            case A_FAN: CcState.setFan((CcState.fanIndex() + 1) % CcState.FAN_MODE.length); break;
            case A_SHOT: mHost.screenshot(); break;
            case A_WIFI: st.toggleWifi(); break;
            case A_OVERDRIVE: CcState.toggleOverdrive(); break;
            case A_BFI: CcState.toggleBfi(); break;
            default: break;
        }
        invalidate();
    }

    /** The panel went to sleep or the page was left: nothing stays held. */
    void reset() {
        cancelHold();
        if (mSlider >= 0) release();
        pressCancel();
    }
}
