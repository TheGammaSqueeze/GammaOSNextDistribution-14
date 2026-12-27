package com.gammaos.secondaryhome;

import android.graphics.Bitmap;

/** One app of the apps page: its name, its launcher activity, and its icon drawn at the page's size. */
final class AppEntry {
    final String label;
    final String pkg;
    final String activity;
    /** null when the app has no icon that could be drawn: the page shows its initial instead. */
    final Bitmap icon;
    /** The first character of the name (a whole character, never half of one). */
    final String initial;

    AppEntry(String label, String pkg, String activity, Bitmap icon) {
        this.label = label;
        this.pkg = pkg;
        this.activity = activity;
        this.icon = icon;
        final String l = label.isEmpty() ? pkg : label;
        initial = l.isEmpty() ? "" : l.substring(0, l.offsetByCodePoints(0, 1));
    }
}
