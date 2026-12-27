package com.gammaos.secondaryhome;

import android.os.SystemProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * The per-app lists the home and the framework share, each a property holding package names
 * separated by commas, continued in the same name with "_1", "_2" and so on, because one property
 * value holds at most 91 characters. The list ends at the first empty continuation, as the
 * framework's reader (DualStackPropertyUtils) and the home's (nanoPkgListRead) end it.
 */
final class CcPkgList {
    /** Apps drawn as one tall canvas over both screens. */
    static final String DUALSTACK = "persist.gammaos.dualstack.pkgs";
    /** Apps run on the default display so they can put a screen of their own on the other one. */
    static final String PRIMARY = "persist.gammaos.nano.primary_pkgs";

    private static final int CAP = 91;

    private CcPkgList() { }

    static List<String> read(String base) {
        final List<String> out = new ArrayList<>();
        add(out, SystemProperties.get(base, ""));
        for (int i = 1; ; i++) {
            final String raw = SystemProperties.get(base + "_" + i, "");
            if (raw.isEmpty()) break;
            add(out, raw);
        }
        return out;
    }

    private static void add(List<String> out, String raw) {
        for (String tok : raw.split(",", -1)) {
            final String t = trim(tok);
            if (!t.isEmpty()) out.add(t);
        }
    }

    /** Spaces and tabs off both ends, nothing else (the readers in C++ and Java agree on that). */
    private static String trim(String s) {
        int a = 0, b = s.length();
        while (a < b && (s.charAt(a) == ' ' || s.charAt(a) == '\t')) a++;
        while (b > a && (s.charAt(b - 1) == ' ' || s.charAt(b - 1) == '\t')) b--;
        return s.substring(a, b);
    }

    static boolean has(String base, String pkg) {
        return pkg != null && !pkg.isEmpty() && read(base).contains(pkg);
    }

    /**
     * Puts a package in the list or takes it out. Nothing is written when the list already is
     * that way. Otherwise the list is packed again: the base first, then the continuations, then
     * whatever continuation a longer list left behind is cleared.
     */
    static void set(String base, String pkg, boolean on) {
        if (pkg == null || pkg.isEmpty()) return;
        final List<String> pkgs = read(base);
        final boolean present = pkgs.contains(pkg);
        if (on == present) return;
        if (on) {
            pkgs.add(pkg);
        } else {
            while (pkgs.remove(pkg)) { }
        }
        final List<String> chunks = new ArrayList<>();
        final StringBuilder cur = new StringBuilder();
        for (String p : pkgs) {
            final int add = cur.length() == 0 ? p.length() : p.length() + 1;
            if (cur.length() > 0 && cur.length() + add > CAP) {
                chunks.add(cur.toString());
                cur.setLength(0);
            }
            if (cur.length() > 0) cur.append(',');
            cur.append(p);
        }
        if (cur.length() > 0) chunks.add(cur.toString());

        SystemProperties.set(base, chunks.isEmpty() ? "" : chunks.get(0));
        int i = 1;
        for (; i < chunks.size(); i++) SystemProperties.set(base + "_" + i, chunks.get(i));
        for (; ; i++) {
            final String key = base + "_" + i;
            if (SystemProperties.get(key, "").isEmpty()) break;
            SystemProperties.set(key, "");
        }
    }
}
