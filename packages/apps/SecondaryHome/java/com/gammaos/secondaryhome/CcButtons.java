package com.gammaos.secondaryhome;

import android.os.SystemProperties;

/**
 * The Control Centre button as the player set it up, in the same properties the framework acts
 * on (PhoneWindowManager.gammaCcKeyEvent) and the home's Buttons page writes:
 *   persist.gammaos.cc.key                        the button's scan code (0 none; unset: the console's own)
 *   persist.gammaos.cc.key.tap / .double / .hold  cc | menu | home | none
 *   persist.gammaos.cc.combo                      "code+code", two buttons held together (unset: none)
 * In Android mode "menu" is what holding the power button shows there, the power menu.
 */
final class CcButtons {
    static final String PROP_KEY = "persist.gammaos.cc.key";
    static final String PROP_COMBO = "persist.gammaos.cc.combo";
    private static final String PROP_OWN = "persist.gammaos.nano.cc.keycode";

    static final String[] GESTURE = {"tap", "double", "hold"};
    private static final String[] GESTURE_DEFAULT = {"cc", "none", "menu"};
    static final String[] ACT_ID = {"cc", "menu", "home", "none"};
    static final String[] ACT_LABEL = {"Control Centre", "Power menu", "Home menu", "Nothing"};
    static final int ACT_CC = 0, ACT_MENU = 1, ACT_NONE = 3;

    private CcButtons() { }

    /** The button in force: the player's choice, else the console's own, else 204 (as the framework). */
    static int code() {
        final int chosen = SystemProperties.getInt(PROP_KEY, -1);
        if (chosen >= 0) return chosen;
        final int own = SystemProperties.getInt(PROP_OWN, 0);
        return own > 0 ? own : 204;
    }

    /** What a gesture (0 press, 1 double press, 2 hold) does, as an index of ACT_ID; unknown is Nothing. */
    static int actIndex(int gesture) {
        final String v = SystemProperties.get("persist.gammaos.cc.key." + GESTURE[gesture],
                GESTURE_DEFAULT[gesture]);
        for (int i = 0; i < ACT_ID.length; i++) if (ACT_ID[i].equals(v)) return i;
        return ACT_NONE;
    }

    /** The next choice for a gesture, round the four. */
    static void cycle(int gesture) {
        final int next = (actIndex(gesture) + 1) % ACT_ID.length;
        SystemProperties.set("persist.gammaos.cc.key." + GESTURE[gesture], ACT_ID[next]);
    }

    /** A button's name in English as a player knows it, or null for one known only by its number. */
    static String englishName(int code) {
        // the button the console was built with for this is its Home button, whatever it sends
        if (code > 0 && code == SystemProperties.getInt(PROP_OWN, 0)) return "Home";
        switch (code) {
            case 0: return "None";
            case 316: case 172: case 102: return "Home";
            case 158: return "Back";
            case 139: return "Menu";
            case 204: return "Apps";
            case 314: return "Select";
            case 315: return "Start";
            case 304: return "A";
            case 305: return "B";
            case 307: return "X";
            case 308: return "Y";
            case 310: return "L1";
            case 311: return "R1";
            case 312: return "L2";
            case 313: return "R2";
            case 317: return "L3";
            case 318: return "R3";
            case 115: return "Volume up";
            case 114: return "Volume down";
            case 88: return "F12";
            default: return null;
        }
    }

    /**
     * A button's name as the page shows it. The labels printed on buttons (Home, Start, A, L1) stay
     * as printed; the words are in the console's language (none, back, the volume keys, a button
     * known by its number). "Home" in the language files is the home screen, not the key.
     */
    static String name(int code) {
        final String en = englishName(code);
        if (en == null) return CcText.trf("Button %d", code);
        switch (en) {
            case "None": case "Back": case "Volume up": case "Volume down": return CcText.tr(en);
            default: return en;
        }
    }

    /** The two codes of the combination, or null when none is set. */
    static int[] combo() {
        final String v = SystemProperties.get(PROP_COMBO, "");
        final int plus = v.indexOf('+');
        if (plus <= 0) return null;
        try {
            final int a = Integer.parseInt(v.substring(0, plus).trim());
            final int b = Integer.parseInt(v.substring(plus + 1).trim());
            return a > 0 && b > 0 ? new int[] {a, b} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** The combination in the console's language, "None" when there is none. */
    static String comboName() {
        final int[] c = combo();
        return c == null ? CcText.tr("None") : name(c[0]) + " + " + name(c[1]);
    }
}
