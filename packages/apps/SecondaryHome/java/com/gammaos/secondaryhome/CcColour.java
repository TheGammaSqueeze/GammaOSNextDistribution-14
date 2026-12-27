package com.gammaos.secondaryhome;

import android.graphics.Color;
import android.os.SystemProperties;

import java.util.Arrays;
import java.util.Calendar;

/**
 * The colours and reading options of the look, from the same settings the nano home uses: its
 * Colour setting ("Original" follows the month) turned into an accent and a recolouring of the
 * backdrop, plus High Contrast, Bold Text, the reading font and Reduce Motion.
 */
final class CcColour {
    static final int INK = 0xF4F8FF;        // text and marks
    static final int MUTED = 0xBDCEE4;      // secondary text, idle marks, hairlines
    static final int BTN_INK = 0x112030;    // ink on the white pill
    static final int SHADE = 0x060D19;      // the dim behind a sheet
    static final int SHEET = 0x0B1D3C;      // the sheet itself
    static final int WHITE = 0xFFFFFF;
    static final int BLACK = 0x000000;
    static final int HOT = 0xFFB28A;        // a chip past 80 degrees
    static final int CHARGE = 0x59EB73;     // the battery while it charges

    static final int FONT_DEFAULT = 0, FONT_ATKINSON = 1, FONT_OPENDYSLEXIC = 2;

    private static final String PROP_COLOUR = "persist.gammaos.nano.ps3xmb.color";
    private static final String PROP_CUSTOM = "persist.gammaos.nano.ps3xmb.color_custom";
    private static final String PROP_FONT = "persist.gammaos.nano.a11y.font";
    private static final String PROP_CONTRAST = "persist.gammaos.nano.a11y.contrast";
    private static final String PROP_BOLD = "persist.gammaos.nano.a11y.bold";
    private static final String PROP_MOTION = "persist.gammaos.nano.a11y.reducemotion";

    private static final int DESIGN_ACCENT = 0x98E8FF;
    private static final int GREY_ACCENT = 0xE2E6EC;
    private static final int MIST = 0x2664CC;     // the hue the design is built on
    private static final int CUSTOM_INDEX = 21;

    /** The Colour setting's presets, 1 to 20 (0 is Original, 21 is Custom). */
    private static final float[][] PRESET = {
            {1f, .957f, 0f}, {.443f, 1f, .208f}, {1f, .235f, .553f}, {0f, .6f, 0f},
            {.667f, .29f, 1f}, {0f, .76f, .69f}, {0f, .15f, .85f}, {1f, 0f, 1f},
            {1f, .541f, .165f}, {.545f, .235f, 0f}, {1f, .18f, .18f}, {.039f, .039f, .047f},
            {.949f, .949f, .961f}, {.549f, .561f, .62f}, {0f, .231f, 1f}, {0f, .737f, .831f},
            {.549f, 1f, 0f}, {1f, .757f, .027f}, {.541f, .169f, .886f}, {.863f, .078f, .235f},
    };
    /** The hue of each month for Original, January first. */
    private static final float[] MONTH_HUE = {
            58.6f, 88.9f, 339.8f, 118.1f, 270.7f, 166.5f, 196.0f, 288.0f, 47.6f, 33.2f, .9f, 214.0f };

    private static final float[] IDENTITY = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    private static final float[] GREY = {
            299 / 1024f, 659 / 1024f, 66 / 1024f,
            196 / 1024f, 761 / 1024f, 66 / 1024f,
            196 / 1024f, 659 / 1024f, 169 / 1024f };

    final int accent;            // 0xRRGGBB
    final float[] matrix;        // row major 3x3, applied to the design's blues
    final int muted;             // 0xRRGGBB, brighter in High Contrast
    final boolean contrast, bold, reduceMotion;
    final int font;

    private CcColour(float[] rgb, boolean contrast, boolean bold, boolean reduceMotion, int font) {
        final float[] hsv = new float[3];
        toHsv(rgb, hsv);
        if (hsv[1] < .15f) {               // black, white and the greys
            accent = GREY_ACCENT;
            matrix = GREY;
        } else {
            final float[] mist = new float[3];
            toHsv(new float[] {Color.red(MIST) / 255f, Color.green(MIST) / 255f,
                    Color.blue(MIST) / 255f}, mist);
            accent = Color.HSVToColor(new float[] {hsv[0], .40f, 1f}) & 0xFFFFFF;
            matrix = turnHue(hsv[0] - mist[0]);
        }
        this.contrast = contrast;
        this.bold = bold;
        this.reduceMotion = reduceMotion;
        this.font = font;
        muted = contrast ? 0xEDEDED : MUTED;
    }

    private CcColour(boolean contrast, boolean bold, boolean reduceMotion, int font) {
        accent = DESIGN_ACCENT;
        matrix = IDENTITY;
        this.contrast = contrast;
        this.bold = bold;
        this.reduceMotion = reduceMotion;
        this.font = font;
        muted = contrast ? 0xEDEDED : MUTED;
    }

    /** The look as the settings have it now. */
    static CcColour read() {
        final boolean contrast = on(PROP_CONTRAST), bold = on(PROP_BOLD), still = on(PROP_MOTION);
        final String f = SystemProperties.get(PROP_FONT, "default");
        final int font = "atkinson".equals(f) ? FONT_ATKINSON
                : "opendyslexic".equals(f) ? FONT_OPENDYSLEXIC : FONT_DEFAULT;
        final int idx = SystemProperties.getInt(PROP_COLOUR, 0);
        float[] rgb = null;
        if (idx >= 1 && idx <= PRESET.length) {
            rgb = PRESET[idx - 1];
        } else if (idx == CUSTOM_INDEX) {
            rgb = parseHex(SystemProperties.get(PROP_CUSTOM, ""));
            // a custom colour that cannot be read is the design's own blue
            if (rgb == null) return new CcColour(contrast, bold, still, font);
        } else {
            final int month = Calendar.getInstance().get(Calendar.MONTH);
            final int c = Color.HSVToColor(new float[] {MONTH_HUE[month % 12], .70f, .80f});
            rgb = new float[] {Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f};
        }
        return new CcColour(rgb, contrast, bold, still, font);
    }

    /** True when b draws the same picture as this look. */
    boolean same(CcColour b) {
        return b != null && accent == b.accent && Arrays.equals(matrix, b.matrix)
                && contrast == b.contrast && bold == b.bold && font == b.font
                && reduceMotion == b.reduceMotion;
    }

    private static boolean on(String prop) {
        final String v = SystemProperties.get(prop, "0");
        return "1".equals(v) || "true".equals(v) || "on".equals(v);
    }

    /** "RRGGBB", with or without a leading '#'; null when it is not a colour. */
    static float[] parseHex(String s) {
        if (s == null) return null;
        s = s.trim();
        if (s.startsWith("#")) s = s.substring(1);
        if (s.length() != 6) return null;
        try {
            final int v = Integer.parseInt(s, 16);
            if (v < 0) return null;
            return new float[] {((v >> 16) & 255) / 255f, ((v >> 8) & 255) / 255f, (v & 255) / 255f};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static void toHsv(float[] rgb, float[] out) {
        final float r = rgb[0], g = rgb[1], b = rgb[2];
        final float mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b)), d = mx - mn;
        out[2] = mx;
        out[1] = mx > 0 ? d / mx : 0;
        float h = 0;
        if (d > 1e-5f) {
            if (mx == r) h = ((g - b) / d) % 6f;
            else if (mx == g) h = (b - r) / d + 2f;
            else h = (r - g) / d + 4f;
            h *= 60f;
            if (h < 0) h += 360f;
        }
        out[0] = h;
    }

    /** A turn of hue that keeps the luminance. */
    private static float[] turnHue(float degrees) {
        final double a = Math.toRadians(degrees);
        final float c = (float) Math.cos(a), s = (float) Math.sin(a);
        final float lr = .213f, lg = .715f, lb = .072f;
        return new float[] {
                lr + c * (1 - lr) - s * lr, lg - c * lg - s * lg, lb - c * lb + s * (1 - lb),
                lr - c * lr + s * .143f, lg + c * (1 - lg) + s * .140f, lb - c * lb - s * .283f,
                lr - c * lr - s * (1 - lr), lg - c * lg + s * lg, lb + c * (1 - lb) + s * lb };
    }

    /** 0xRRGGBB with an alpha of 0 to 1. */
    static int argb(int rgb, float alpha) {
        final int a = Math.round(Math.max(0f, Math.min(1f, alpha)) * 255f);
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    /** From a to b by t, 0xRRGGBB. */
    static int mix(int a, int b, float t) {
        final int r = Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t);
        final int g = Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t);
        final int bl = Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t);
        return (r << 16) | (g << 8) | bl;
    }
}
