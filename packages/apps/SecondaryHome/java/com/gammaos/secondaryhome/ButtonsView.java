package com.gammaos.secondaryhome;

import android.content.Context;
import android.view.MotionEvent;

/**
 * The fourth page: which button calls the Control Centre, what a press, a double press and a hold
 * of it do, and a combination of two buttons that calls it too. The framework acts on the same
 * properties (see CcButtons); the button and the combination are chosen by pressing them, on the
 * capture sheet. The home's renderCcButtons.
 */
final class ButtonsView extends CcPage {
    private static final int ROWS = 5;
    private static final String[] LABEL = {"Control Centre button", "Press", "Double press", "Hold",
            "Button combination"};
    private static final String[] DESC = {"Tap here, then press the button to use", "A short press of the button",
            "Two quick presses. A single press then waits a moment", "The button held for half a second",
            "Two buttons held together call it too"};
    private static final String[] ICON = {"pad", "tap", "tap", "timer", "pad"};

    private float mDownX, mDownY;

    ButtonsView(Context ctx, Host host) {
        super(ctx, host, "cc-buttons");
    }

    @Override
    protected long fixedSig() {
        long h = mix(13, CcButtons.code());
        for (int g = 0; g < 3; g++) h = mix(h, CcButtons.actIndex(g));
        final int[] combo = CcButtons.combo();
        h = mix(h, combo == null ? 0 : combo[0] * 4096L + combo[1]);
        return mix(h, mPress);
    }

    @Override
    protected void drawFixed() {
        final CcLook l = mLook;
        l.brand();
        l.title(CcText.caps("Control Centre"), "", CcText.tr("Buttons"), l.uw - CcLook.MARGIN);
        for (int i = 0; i < ROWS; i++) {
            final String val;
            final boolean on;
            if (i == 0) {
                final int c = CcButtons.code();
                val = CcButtons.name(c);
                on = c > 0;
            } else if (i == 4) {
                on = CcButtons.combo() != null;
                val = CcButtons.comboName();
            } else {
                final int a = CcButtons.actIndex(i - 1);
                val = CcText.tr(CcButtons.ACT_LABEL[a]);
                on = a != CcButtons.ACT_NONE;
            }
            l.row(i, ICON[i], CcText.tr(LABEL[i]), CcText.tr(DESC[i]), val, on, mPress == i);
        }
        l.foot(CcText.tr("Holding Back always exits the app, whatever is chosen here."));
    }

    @Override
    protected long liveSig() {
        final CcState st = mHost.state();
        return mix(mix(9, st.battPct * 7L + st.battState), st.clock);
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
        if (row < 0) return;
        if (row == 0 || row == 4) {
            mHost.openCapture(row == 0 ? 1 : 2);
            return;
        }
        CcButtons.cycle(row - 1);
        invalidate();
    }
}
