package com.gammaos.secondaryhome;

/**
 * The list a held Shader or Fan tile opens over the dimmed page. A tap on a row picks it and
 * closes the list, a tap on its title keeps it open, a tap outside closes it. The home's
 * renderCcPicker and ccOnPickerTap.
 */
final class PickerSheet implements CcPager.Sheet {
    static final int SHADER = 1, FAN = 2;
    private static final float W = 400, ROW = 54, HEAD = 62;

    private final int mWhich;
    private final float[] mR = new float[4];

    PickerSheet(int which) {
        mWhich = which;
    }

    private int rows() {
        if (mWhich == FAN) return CcState.FAN_MODE.length;
        return CcState.shaderHasCustom() ? CcState.SHADER_TYPE.length : CcState.SHADER_TYPE.length - 1;
    }

    private void rect(CcLook l, int rows) {
        mR[2] = W;
        mR[3] = HEAD + rows * ROW + 14;
        mR[0] = (l.uw - mR[2]) * .5f;
        mR[1] = (l.uh - mR[3]) * .5f;
    }

    @Override
    public void draw(CcLook l) {
        final int rows = rows();
        rect(l, rows);
        final float x = mR[0], y = mR[1], w = mR[2];
        l.sheet(x, y, w, mR[3], CcText.caps(mWhich == FAN ? "Fan" : "Shader"));
        l.hline(x + 24, x + w - 24, y + HEAD - 8, l.col.muted, .2f);
        final int cur = mWhich == FAN ? CcState.fanIndex() : CcState.shaderIndex();
        for (int i = 0; i < rows; i++) {
            final float ry = y + HEAD + i * ROW;
            final boolean sel = i == cur;
            if (sel) l.wash(x + 12, ry, w - 24, ROW);
            final String label = mWhich == FAN ? CcState.FAN_LABEL[i] : CcState.SHADER_LABEL[i];
            l.text(CcText.tr(label), x + 32, ry + 34, 17, sel ? CcText.MEDIUM : CcText.REGULAR, CcColour.INK, 1f,
                    CcLook.LEFT, w - 100);
            if (sel) l.icon("check", x + w - 52, ry + 16, 22, l.col.accent, 1f);
            else if (i < rows - 1) l.hline(x + 32, x + w - 24, ry + ROW, l.col.muted, .12f);
        }
    }

    @Override
    public boolean tap(CcLook l, float px, float py) {
        final int rows = rows();
        rect(l, rows);
        final float x = mR[0], y = mR[1], w = mR[2], h = mR[3];
        if (px >= x && px <= x + w && py >= y + HEAD && py < y + HEAD + rows * ROW) {
            final int i = (int) ((py - y - HEAD) / ROW);
            if (mWhich == FAN) CcState.setFan(i);
            else CcState.applyShader(i);
            return false;
        }
        // the title keeps it open; anywhere outside the sheet closes it
        return px >= x && px <= x + w && py >= y && py <= y + h;
    }
}
