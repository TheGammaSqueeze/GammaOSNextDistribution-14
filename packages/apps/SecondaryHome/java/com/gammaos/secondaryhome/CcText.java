package com.gammaos.secondaryhome;

import android.graphics.Typeface;
import android.graphics.fonts.Font;
import android.graphics.fonts.FontFamily;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * The words and faces of the look. Both come from the image, where the nano home keeps them: the
 * translations as one JSON table per language keyed by the English text, and Inter in its
 * weights. An image without them still works, in English and in the system's face.
 */
final class CcText {
    private static final String TAG = "SecondaryHome";
    private static final String I18N = "/system/etc/gammaos-nano/i18n/";
    private static final String FONTS = "/system/etc/nano_xmb/fonts/";

    static final int REGULAR = 0, MEDIUM = 1, SEMIBOLD = 2;

    // ---- the words -------------------------------------------------------------------------

    private static String sCode = "";
    private static Locale sLocale = Locale.ROOT;
    private static Map<String, String> sTable = Collections.emptyMap();

    private CcText() { }

    /** The table's file name for a language, empty when it is English or has no table. */
    static String codeFor(Locale l) {
        switch (l.getLanguage()) {
            case "zh": {
                final String c = l.getCountry(), s = l.getScript();
                final boolean traditional = "Hant".equals(s)
                        || (s.isEmpty() && ("TW".equals(c) || "HK".equals(c) || "MO".equals(c)));
                return traditional ? "zh-tw" : "zh-cn";
            }
            case "ar": case "de": case "es": case "fr": case "it": case "ja": case "ko":
            case "nl": case "pl": case "pt": case "ru": case "tr":
                return l.getLanguage();
            default:
                return "";
        }
    }

    /** Follow the console's language. True when the words changed. */
    static synchronized boolean setLocale(Locale l) {
        final String code = codeFor(l);
        sLocale = code.isEmpty() ? Locale.ROOT : l;
        if (code.equals(sCode)) return false;
        sCode = code;
        sTable = code.isEmpty() ? Collections.emptyMap() : load(code);
        return true;
    }

    private static Map<String, String> load(String code) {
        final File f = new File(I18N + code + ".json");
        try {
            final JSONObject o = new JSONObject(
                    new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            final Map<String, String> out = new HashMap<>(o.length() * 2);
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                final String k = it.next(), v = o.optString(k, "");
                if (!v.isEmpty()) out.put(k, v);
            }
            return out;
        } catch (IOException | JSONException | RuntimeException e) {
            Log.w(TAG, "no translations for " + code + ": " + e);
            return Collections.emptyMap();
        }
    }

    /** The text in the console's language, or as it is when the table does not have it. */
    static synchronized String tr(String english) {
        final String v = sTable.get(english);
        return v != null ? v : english;
    }

    /**
     * The text as one place of the page shows it: a table may hold a shorter "place|text" entry
     * where its usual words do not fit there ("Tile|Top screen"); otherwise as tr().
     */
    static synchronized String trAt(String place, String english) {
        final String v = sTable.get(place + "|" + english);
        return v != null ? v : tr(english);
    }

    /** A translated pattern with one text or number in it; a pattern that does not fit is skipped. */
    static String trf(String english, Object arg) {
        try {
            return String.format(Locale.ROOT, tr(english), arg);
        } catch (RuntimeException e) {
            return String.format(Locale.ROOT, english, arg);
        }
    }

    /** The translated text in capitals, by the rules of its own language. */
    static synchronized String caps(String english) {
        final String v = sTable.get(english);
        return v != null ? v.toUpperCase(sLocale) : english.toUpperCase(Locale.ROOT);
    }

    /** A text already in the console's language, in capitals by the rules of that language. */
    static synchronized String upper(String shown) {
        return shown.toUpperCase(sLocale);
    }

    /** The table in use ("" for English), so a drawing made in one language is redone in another. */
    static synchronized String code() {
        return sCode;
    }

    /**
     * True when letters may be spaced apart: joined scripts (Arabic) would come apart and the
     * wide ones (Chinese, Japanese, Korean) have their own spacing.
     */
    static boolean spaced(String s) {
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c < 0x0530) continue;                      // Latin, Greek, Cyrillic
            if (c >= 0x1E00 && c < 0x2100) continue;       // more Latin, punctuation
            return false;
        }
        return true;
    }

    // ---- the faces -------------------------------------------------------------------------

    private static final Map<String, Typeface> sFaces = new HashMap<>();

    /**
     * The face for a weight: Inter, unless the player chose a reading font or Bold Text, which
     * win everywhere as in the nano home.
     */
    static synchronized Typeface face(int weight, CcColour look) {
        final boolean bold = look.bold;
        if (look.font == CcColour.FONT_ATKINSON) {
            return file(bold ? "atkinson-hyperlegible-bold.ttf" : "atkinson-hyperlegible-regular.ttf", bold ? 700 : 400);
        }
        if (look.font == CcColour.FONT_OPENDYSLEXIC) {
            return file(bold ? "opendyslexic-bold.otf" : "opendyslexic-regular.otf", bold ? 700 : 400);
        }
        if (bold) return Typeface.create(Typeface.SANS_SERIF, 700, false);
        switch (weight) {
            case SEMIBOLD: return file("inter-semibold.ttf", 600);
            case MEDIUM: return file("inter-medium.ttf", 500);
            default: return file("inter-regular.ttf", 400);
        }
    }

    /** A font of the image with the system's fonts behind it for the scripts it does not have. */
    private static Typeface file(String name, int weight) {
        Typeface t = sFaces.get(name);
        if (t != null) return t;
        try {
            final FontFamily family = new FontFamily.Builder(
                    new Font.Builder(new File(FONTS + name)).build()).build();
            t = new Typeface.CustomFallbackBuilder(family)
                    .setStyle(new android.graphics.fonts.FontStyle(weight,
                            android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT))
                    .setSystemFallback("sans-serif")
                    .build();
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "font " + name + " is not usable: " + e);
            t = Typeface.create(Typeface.SANS_SERIF, weight, false);
        }
        sFaces.put(name, t);
        return t;
    }
}
