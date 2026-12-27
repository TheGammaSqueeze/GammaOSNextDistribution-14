package com.gammaos.secondaryhome;

import android.app.ActivityTaskManager;
import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.provider.Settings;
import android.text.format.DateFormat;
import android.util.Log;
import android.view.Display;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Live state and actions of the Control Centre, read from the same properties, sysfs nodes and
 * settings as the home's Control Centre (frameworks/base/cmds/gammaos-nano/NanoControlCenter.cpp),
 * at the same pace: CPU, GPU and the clock every 500 ms; temperatures, memory, battery and the
 * backlights every second; volume and Wi-Fi every 2 s. The app runs as the system uid, so the
 * backlight nodes (system:system 0644) are writable and every read below is allowed.
 */
final class CcState {
    private static final String TAG = "SecondaryHome";

    static final String PROP_PERF = "persist.gammaos.performance_mode";
    static final String PROP_SPLIT = "persist.gammaos.multidisplay.split_brightness";
    static final String PROP_BOTTOM_LEVEL = "persist.gammaos.nano.brightness.bottom";
    static final String PROP_SHADER = "persist.gammaos.shader.enable";
    static final String PROP_EQ = "persist.sys.gammaeq.enable";
    static final String PROP_MOUSE = "sys.gammaos.gamepad.mouse_active";
    static final String PROP_FAN_TILE = "persist.gammaos.nano.cc.fantile";
    static final String PROP_FAN_MODE = "persist.gammaos.fan_mode";
    static final String PROP_SHADER_TYPE = "persist.gammaos.shader.type";
    static final String PROP_SHADER_PRESET = "persist.gammaos.shader.custom.preset";
    static final String PROP_OVERDRIVE = "persist.gammaos.overdrive.enable";
    static final String PROP_OVERDRIVE_DEFAULT = "ro.gammaos.overdrive.default";
    static final String PROP_BFI = "persist.gammaos.bfi.enable";
    static final String PROP_BFI_LEVEL = "persist.gammaos.bfi.level";
    static final String PROP_D1_OVERRIDE = "sys.gammaos.multidisplay.split_brightness.d1.override";
    static final String PROP_D1_LAST = "persist.gammaos.multidisplay.split_brightness.d1.last";
    static final String PROP_D1_IS_TOP = "persist.gammaos.nano.cc.d1_is_top";
    static final String PROP_MULTIVOL = "persist.gammaos.audio.multivolume";
    static final String PROP_DUALSTACK = "sys.gammaos.dualstack.active";
    static final String PROP_DOUBLETAP = "persist.gammaos.nano.cc.doubletapwake";
    static final String PROP_TIMEOUT = "persist.gammaos.nano.cc.sleeptimeout";
    static final String PROP_CLOCK12 = "persist.gammaos.nano.clock12";
    static final String PROP_BATT_TEST = "sys.gammaos.nano.batt.test";
    static final String VOLUME_MAP = "gammaos_audio_display_volume_map";
    private static final String OVERDRIVE_CONF = "/vendor/etc/gammaos/overdrive.conf";

    /**
     * Shader choices of the hold picker, in persist.gammaos.shader.type terms (the ShaderControl
     * modes). Index 0 is Off; Custom is offered only once a custom preset has been chosen.
     */
    static final String[] SHADER_TYPE = {"", "crt-simple", "lcd3x", "lcd-shader", "blur-fill", "custom"};
    static final String[] SHADER_LABEL = {"Off", "CRT", "LCD 3x", "LCD Shader", "Blur Fill", "Custom"};
    /** Fan modes (the quick settings Fan tile's values) in the order a tap goes round them. */
    static final String[] FAN_MODE = {"auto", "cool", "max", "off"};
    static final String[] FAN_LABEL = {"Auto", "Cool", "Max", "Off"};

    /** The charge, as the home tells it: never full from the percentage, only from the cable. */
    static final int BATT_ON_BATTERY = 0, BATT_CHARGING = 1, BATT_FULL = 2, BATT_HELD = 3;

    // ---- live values: written on the worker, read on the UI thread. A torn frame shows one old
    // ---- number at worst, so plain volatile fields are enough.
    volatile int cpuMhz, cpuMaxMhz = 2000;
    volatile int gpuMhz, gpuMaxMhz = 1;
    volatile int socTempC, gpuTempC;
    volatile int ramUsedMb, ramTotalMb;
    volatile int battPct, battState = BATT_ON_BATTERY;
    /** Charging, or full on the cable: the header draws the charge in green with a bolt. */
    volatile boolean charging;
    volatile float watts;
    volatile int briTop, briTopMax = 255, briBot, briBotMax = 255;
    volatile int volCur, volMin, volMax = 15, volTop, volBot;
    volatile boolean multiVol;
    volatile boolean wifiOn;
    volatile String clock = "";
    volatile Ctx ctx = Ctx.NONE;
    /** The slider a finger holds: the worker then leaves the value it drags alone. */
    volatile int heldSlider = -1;

    /** The panel this Control Centre is on, and the other one, where the games are. */
    final int ownDisplay, contentDisplay;

    private long mLastSlowMs, mLastVolMs;
    private boolean mPrimed;
    private final String mBlTop, mBlBot;
    private int mKgsl = -1;
    private long mGpuHwMax;
    private final Map<Integer, Integer> mCpuMax = new HashMap<>();
    private String mSocZone, mGpuZone;     // the temp node of each, "" when the console has none
    private String mBattDir;               // the battery's supply folder, "" when there is none

    private final Context mContext;
    private final AudioManager mAudio;
    private final WifiManager mWifi;
    private final PackageManager mPm;
    private final Map<String, String> mLabels = Collections.synchronizedMap(new HashMap<>());

    CcState(Context ctx, int own, int content) {
        mContext = ctx.getApplicationContext();
        mAudio = mContext.getSystemService(AudioManager.class);
        mWifi = mContext.getSystemService(WifiManager.class);
        mPm = mContext.getPackageManager();
        ownDisplay = own;
        contentDisplay = content;
        mBlBot = backlightDir(true);
        mBlTop = backlightDir(false);
    }

    static String backlightDir(boolean bottom) {
        return "/sys/class/backlight/" + (bottom
                ? SystemProperties.get("persist.gammaos.nano.cc.bl_bottom", "backlight")
                : SystemProperties.get("persist.gammaos.nano.cc.bl_top", "backlight1"));
    }

    String blBri(boolean bottom) { return (bottom ? mBlBot : mBlTop) + "/brightness"; }
    String blMax(boolean bottom) { return (bottom ? mBlBot : mBlTop) + "/max_brightness"; }

    // ------------------------------------------------------------------ the panels

    /** The console's second built-in panel, or -1: a monitor or a virtual display is not one. */
    static int secondPanel(Context c) {
        final DisplayManager dm = c.getSystemService(DisplayManager.class);
        if (dm == null) return -1;
        for (Display d : dm.getDisplays()) {
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY && d.getType() == Display.TYPE_INTERNAL) {
                return d.getDisplayId();
            }
        }
        return -1;
    }

    /**
     * The bottom panel, by the framework's rule (PhoneWindowManager.gammaBottomDisplayId): the
     * vendor's choice, else the default display when the console has two panels, else none (-1).
     */
    static int bottomDisplay(Context c) {
        final int named = SystemProperties.getInt("persist.gammaos.nano.cc.bottomdisplay", -1);
        if (named >= 0) return named;
        return secondPanel(c) >= 0 ? Display.DEFAULT_DISPLAY : -1;
    }

    /** The panel the games are on, by the framework's rule (gammaTopDisplayId). */
    static int topDisplay(Context c) {
        final int named = SystemProperties.getInt("persist.gammaos.nano.cc.topdisplay", -1);
        if (named >= 0) return named;
        final int second = secondPanel(c);
        return second >= 0 && bottomDisplay(c) == Display.DEFAULT_DISPLAY ? second : Display.DEFAULT_DISPLAY;
    }

    /** The other panel of a Control Centre on display own. */
    static int contentFor(Context c, int own) {
        final int top = topDisplay(c);
        if (top != own) return top;
        final int bottom = bottomDisplay(c);
        if (bottom >= 0 && bottom != own) return bottom;
        return own == Display.DEFAULT_DISPLAY ? Math.max(secondPanel(c), 0) : Display.DEFAULT_DISPLAY;
    }

    // ------------------------------------------------------------------ polling

    /** One step of the poll; call every 500 ms from a worker thread. */
    void poll() {
        final long t = SystemClock.uptimeMillis();
        readCpu();
        readGpu();
        readClock();
        if (!mPrimed || t - mLastSlowMs >= 1000) {
            if (mSocZone == null) mSocZone = zone("soc-thermal", "cpuss-0", "cpu-1-0", "cpu-0-0", "cpu0-thermal", "apss-0");
            if (mGpuZone == null) mGpuZone = zone("gpu-thermal", "gpu", "gpuss-0", "gpu0-thermal");
            socTempC = mSocZone.isEmpty() ? 0 : readInt(mSocZone, 0) / 1000;
            gpuTempC = mGpuZone.isEmpty() ? 0 : readInt(mGpuZone, 0) / 1000;
            readRam();
            readBattery();
            if (heldSlider < 0) readBrightness();
            mLastSlowMs = t;
        }
        if ((!mPrimed || t - mLastVolMs >= 2000) && heldSlider < 0) {
            readVolume();
            wifiOn = mWifi != null && mWifi.isWifiEnabled();
            mLastVolMs = t;
        }
        mPrimed = true;
    }

    /**
     * The fastest core's clock against that same core's top clock. (The fraction used to be the
     * fastest core against cpu0's top, which is a little core on a big.LITTLE chip.)
     */
    private void readCpu() {
        int best = -1, bestKhz = 0;
        for (int c = 0; c < 16; c++) {
            final String dir = "/sys/devices/system/cpu/cpu" + c;
            if (c >= 8 && !new File(dir).exists()) break;
            final int khz = readInt(dir + "/cpufreq/scaling_cur_freq", 0);
            if (khz > bestKhz) {
                bestKhz = khz;
                best = c;
            }
        }
        if (best < 0) return;
        cpuMhz = bestKhz / 1000;
        Integer mx = mCpuMax.get(best);
        if (mx == null) {
            mx = readInt("/sys/devices/system/cpu/cpu" + best + "/cpufreq/cpuinfo_max_freq", 0);
            mCpuMax.put(best, mx);
        }
        if (mx > 0) cpuMaxMhz = mx / 1000;
    }

    private void readGpu() {
        // Qualcomm exposes kgsl nodes; Rockchip a devfreq folder.
        if (mKgsl < 0) {
            mKgsl = (new File("/sys/class/kgsl/kgsl-3d0/gpuclk").canRead()
                    && !new File("/sys/class/devfreq/fde60000.gpu/cur_freq").canRead()) ? 1 : 0;
        }
        if (mKgsl == 1) {
            final long cur = readLong("/sys/class/kgsl/kgsl-3d0/gpuclk", 0);
            if (mGpuHwMax <= 0) mGpuHwMax = readLong("/sys/class/kgsl/kgsl-3d0/max_gpuclk", 0);
            if (cur > 0) gpuMhz = (int) (cur / 1000000);
            if (mGpuHwMax > 0) gpuMaxMhz = (int) (mGpuHwMax / 1000000);
            return;
        }
        final long cur = readLong("/sys/class/devfreq/fde60000.gpu/cur_freq", 0);
        // the fill is the clock against the highest step, not the cap a performance mode sets
        if (mGpuHwMax <= 0) {
            final String opps = readLine("/sys/class/devfreq/fde60000.gpu/available_frequencies");
            if (opps != null) {
                for (String s : opps.trim().split("\\s+")) {
                    try {
                        mGpuHwMax = Math.max(mGpuHwMax, Long.parseLong(s));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
            if (mGpuHwMax <= 0) mGpuHwMax = readLong("/sys/class/devfreq/fde60000.gpu/max_freq", 900000000L);
        }
        if (cur > 0) gpuMhz = (int) (cur / 1000000);
        if (mGpuHwMax > 0) gpuMaxMhz = (int) (mGpuHwMax / 1000000);
    }

    /** The temp node of the first thermal zone whose type is one of the names, in that order; looked for once. */
    private static String zone(String... want) {
        final Map<String, String> byType = new HashMap<>();
        for (int z = 0; z < 128; z++) {
            final String base = "/sys/class/thermal/thermal_zone" + z;
            final String type = readLine(base + "/type");
            if (type == null) {
                if (!new File(base).exists()) break;
                continue;
            }
            byType.putIfAbsent(type.trim(), base + "/temp");
        }
        for (String w : want) {
            final String p = byType.get(w);
            if (p != null) return p;
        }
        return "";
    }

    private void readRam() {
        long total = 0, avail = 0;
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String l;
            while ((l = r.readLine()) != null) {
                if (l.startsWith("MemTotal:")) total = kb(l);
                else if (l.startsWith("MemAvailable:")) avail = kb(l);
                if (total > 0 && avail > 0) break;
            }
        } catch (IOException ignored) {
            return;
        }
        if (total > 0) {
            ramTotalMb = (int) (total / 1024);
            ramUsedMb = (int) ((total - avail) / 1024);
        }
    }

    private static long kb(String l) {
        final String[] f = l.trim().split("\\s+");
        try {
            return Long.parseLong(f[1]);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private void readClock() {
        final Calendar c = Calendar.getInstance();
        final int hh = c.get(Calendar.HOUR_OF_DAY), mm = c.get(Calendar.MINUTE);
        if (clock12(mContext)) {
            final int h = hh % 12 == 0 ? 12 : hh % 12;
            clock = String.format(Locale.ROOT, "%d:%02d %s", h, mm, CcText.tr(hh < 12 ? "AM" : "PM"));
        } else {
            clock = String.format(Locale.ROOT, "%02d:%02d", hh, mm);
        }
    }

    /** 12 hour clock: the home's setting (the system mirrors its own into it), else the system's. */
    static boolean clock12(Context c) {
        final String v = SystemProperties.get(PROP_CLOCK12, "");
        if ("1".equals(v)) return true;
        if ("0".equals(v)) return false;
        return !DateFormat.is24HourFormat(c);
    }

    // ------------------------------------------------------------------ the battery

    private static final String PS = "/sys/class/power_supply/";

    private void readBattery() {
        final String test = SystemProperties.get(PROP_BATT_TEST, "");
        if (!test.isEmpty() && applyBatteryTest(test)) return;
        if (mBattDir == null) mBattDir = findBattery();
        if (mBattDir.isEmpty()) return;
        battPct = clamp(readInt(mBattDir + "capacity", battPct), 0, 100);
        final long uv = readLong(mBattDir + "voltage_now", 0);
        final long ua = Math.abs(readLong(mBattDir + "current_now", 0));
        watts = (float) ((uv / 1e6) * (ua / 1e6));
        final String s = readLine(mBattDir + "status");
        battState = batteryStateOf(s == null ? "" : s.trim(), battState);
        charging = battState == BATT_CHARGING || battState == BATT_FULL;
    }

    /**
     * The state a battery status gives. Full and Not charging count only on external power (a
     * gauge can say Full off the cable); anything unreadable keeps the state before it.
     */
    static int batteryStateOf(String status, int previous) {
        switch (status) {
            case "Charging": return BATT_CHARGING;
            case "Full": return externalPower() ? BATT_FULL : BATT_ON_BATTERY;
            case "Not charging": return externalPower() ? BATT_HELD : BATT_ON_BATTERY;
            case "Discharging": return BATT_ON_BATTERY;
            default: return previous;
        }
    }

    /**
     * External power: a supply that is not the battery says online, or a USB supply says present
     * (on a PC port the Duo Lite's usb supply keeps online at 0 while present is 1).
     */
    static boolean externalPower() {
        final File[] supplies = new File(PS).listFiles();
        if (supplies == null) return false;
        for (File f : supplies) {
            final String type = readLine(f.getPath() + "/type");
            final String t = type == null ? "" : type.trim();
            if (!"Battery".equals(t) && readInt(f.getPath() + "/online", 0) == 1) return true;
            if ((t.startsWith("USB") || "usb".equals(f.getName()))
                    && readInt(f.getPath() + "/present", 0) == 1) {
                return true;
            }
        }
        return false;
    }

    /** The battery's folder: battery, cw2015-battery, bat, then the first supply of type Battery. */
    private static String findBattery() {
        for (String n : new String[] {"battery", "cw2015-battery", "bat"}) {
            if (new File(PS + n + "/capacity").canRead()) return PS + n + "/";
        }
        final File[] supplies = new File(PS).listFiles();
        if (supplies != null) {
            for (File f : supplies) {
                final String type = readLine(f.getPath() + "/type");
                if (type != null && "Battery".equals(type.trim())) return f.getPath() + "/";
            }
        }
        return "";
    }

    /**
     * The test property, never persisted: "percent,state", state one of battery, charging, full,
     * held (or their numbers 0 to 3). False when it cannot be read, and the real battery is read.
     */
    private boolean applyBatteryTest(String v) {
        final int comma = v.indexOf(',');
        if (comma <= 0) return false;
        try {
            final int pct = Integer.parseInt(v.substring(0, comma).trim());
            final String s = v.substring(comma + 1).trim().toLowerCase(Locale.ROOT);
            final int st;
            switch (s) {
                case "battery": case "on_battery": case "0": st = BATT_ON_BATTERY; break;
                case "charging": case "1": st = BATT_CHARGING; break;
                case "full": case "2": st = BATT_FULL; break;
                case "held": case "3": st = BATT_HELD; break;
                default: return false;
            }
            battPct = clamp(pct, 0, 100);
            battState = st;
            charging = st == BATT_CHARGING || st == BATT_FULL;
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ brightness and volume

    void readBrightness() {
        briTop = readInt(blBri(false), briTop);
        briTopMax = readInt(blMax(false), 255);
        briBot = readInt(blBri(true), briBot);
        briBotMax = readInt(blMax(true), 255);
    }

    private void readVolume() {
        if (mAudio == null) return;
        final int cur = mAudio.getStreamVolume(AudioManager.STREAM_MUSIC);
        final int lo = mAudio.getStreamMinVolume(AudioManager.STREAM_MUSIC);
        final int hi = mAudio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (hi > lo && cur >= lo) {
            volCur = cur;
            volMin = lo;
            volMax = hi;
        }
        // A volume per screen (AudioService applies the settings map live): only where the
        // vendor enables it and no dual stack app spans both panels, as in the home.
        final boolean mv = SystemProperties.getBoolean(PROP_MULTIVOL, false)
                && !SystemProperties.getBoolean(PROP_DUALSTACK, false);
        int bot = volCur, top = volCur;
        if (mv) {
            final String map = Settings.Global.getString(mContext.getContentResolver(), VOLUME_MAP);
            if (map != null) {
                for (String tok : map.split("[;\\s]")) {
                    final int eq = tok.indexOf('=');
                    if (eq <= 0) continue;
                    try {
                        final int id = Integer.parseInt(tok.substring(0, eq).trim());
                        final int v = Integer.parseInt(tok.substring(eq + 1).trim());
                        if (id == ownDisplay) bot = v;
                        else if (id == contentDisplay) top = v;
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        volTop = top;
        volBot = bot;
        multiVol = mv;
    }

    void setMasterVolume(int v) {
        v = clamp(v, volMin, volMax);
        if (mAudio != null) mAudio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
    }

    void setDisplayVolumeMap(int bot, int top) {
        bot = clamp(bot, volMin, volMax);
        top = clamp(top, volMin, volMax);
        final ContentResolver cr = mContext.getContentResolver();
        Settings.Global.putString(cr, VOLUME_MAP, ownDisplay + "=" + bot + ";" + contentDisplay + "=" + top);
    }

    /**
     * Keeps a released brightness slider over a sleep and wake, as the home does on release: the
     * panel on the framework's split slot d1 goes through the d1 override (with split brightness
     * on), the other through the system brightness setting.
     */
    void persistBrightness(int slider) {
        final boolean d1IsTop = SystemProperties.getBoolean(PROP_D1_IS_TOP, true);
        final int d1Slider = d1IsTop ? 0 : 1;
        final int v = slider == 0 ? briTop : briBot;
        if (slider == d1Slider && splitOn()) {
            SystemProperties.set(PROP_D1_OVERRIDE, Integer.toString(v));
            SystemProperties.set(PROP_D1_LAST, Integer.toString(v));
            return;
        }
        final int mx = slider == 0 ? briTopMax : briBotMax;
        final int lvl = clamp(mx > 0 ? Math.round(v * 255f / mx) : v, 1, 255);
        Settings.System.putInt(mContext.getContentResolver(),
                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
        Settings.System.putInt(mContext.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, lvl);
    }

    // ------------------------------------------------------------------ whose screens these are

    /**
     * What the two panels show, for the page's caption and title, its pills and the rows that
     * belong to the running app. English keys; the pages translate them as they draw.
     */
    static final class Ctx {
        static final Ctx NONE = new Ctx(null, -1, null, false, "", Collections.emptySet(), null,
                "Top screen", "", "", "", false, false);
        /** The app with a task on this Control Centre's panel (top one first), or null. */
        final String bottomPkg;
        final int bottomTask;
        /** The app in front on the other panel, or null. */
        final String topPkg;
        /** That app has both screens: it presents here, or it is in the dual stack or primary list. */
        final boolean both;
        /** The package presenting on this panel (sys.gammaos.presentation.<id>), "" when none. */
        final String presenting;
        /** Every package with a task on this panel. */
        final Set<String> ownPkgs;
        /** The app the Dual Screen Mode row is about, or null. */
        final String dualApp;
        final String kicker, kind, title, exitLabel;
        final boolean pills, back;

        Ctx(String bottomPkg, int bottomTask, String topPkg, boolean both, String presenting,
                Set<String> ownPkgs, String dualApp, String kicker, String kind, String title,
                String exitLabel, boolean pills, boolean back) {
            this.bottomPkg = bottomPkg;
            this.bottomTask = bottomTask;
            this.topPkg = topPkg;
            this.both = both;
            this.presenting = presenting;
            this.ownPkgs = ownPkgs;
            this.dualApp = dualApp;
            this.kicker = kicker;
            this.kind = kind;
            this.title = title;
            this.exitLabel = exitLabel;
            this.pills = pills;
            this.back = back;
        }

        /** Everything the page draws from it, as one number. */
        long sig() {
            long h = CcLook.mix(17, kicker);
            h = CcLook.mix(h, kind);
            h = CcLook.mix(h, title);
            h = CcLook.mix(h, exitLabel);
            h = CcLook.mix(h, dualApp);
            return CcLook.mix(h, (pills ? 1 : 0) | (back ? 2 : 0));
        }
    }

    private static final class TaskRef {
        final String pkg;
        final int id;

        TaskRef(String pkg, int id) {
            this.pkg = pkg;
            this.id = id;
        }
    }

    /**
     * Reads what both panels show. Worker thread (binder calls). overlay: this Control Centre was
     * called over an app on purpose, so it offers the way back to a "both screens" app.
     */
    void readContext(boolean overlay) {
        final String presenting = SystemProperties.get("sys.gammaos.presentation." + ownDisplay, "");
        final Set<String> own = new HashSet<>();
        final TaskRef bottom = firstTask(ownDisplay, false, own);
        final TaskRef top = contentDisplay != ownDisplay ? firstTask(contentDisplay, true, null) : null;
        final String topPkg = top != null ? top.pkg : (!presenting.isEmpty() ? presenting : null);
        String kicker = "Top screen", kind = "", title = "", exit = "";
        boolean pills = false, back = false, both = false;
        if (bottom != null) {
            // an app on this screen, the Control Centre over it or resting in front of it
            kicker = "Bottom screen";
            kind = "App";
            title = label(bottom.pkg);
            exit = "Close app";
            pills = true;
            back = true;
        } else if (topPkg != null) {
            both = presenting.equals(topPkg) || CcPkgList.has(CcPkgList.DUALSTACK, topPkg)
                    || CcPkgList.has(CcPkgList.PRIMARY, topPkg);
            kicker = both ? "Both screens" : "Top screen";
            kind = "App";
            title = label(topPkg);
            exit = "Exit app";
            pills = true;
            back = both && overlay;
        }
        String dual = topPkg != null ? topPkg
                : bottom != null && CcPkgList.has(CcPkgList.PRIMARY, bottom.pkg) ? bottom.pkg : null;
        if (dual != null && CcPkgList.has(CcPkgList.DUALSTACK, dual)) dual = null;
        ctx = new Ctx(bottom != null ? bottom.pkg : null, bottom != null ? bottom.id : -1, topPkg,
                both, presenting, own, dual, kicker, kind, title, exit, pills, back);
    }

    /**
     * The app task first in line on a display: not a home, not this app. allPkgs, when given,
     * collects the package of every task there.
     */
    private TaskRef firstTask(int display, boolean visibleOnly, Set<String> allPkgs) {
        final String self = mContext.getPackageName();
        TaskRef first = null;
        try {
            final List<ActivityTaskManager.RootTaskInfo> tasks =
                    ActivityTaskManager.getService().getAllRootTaskInfosOnDisplay(display);
            if (tasks == null) return null;
            for (ActivityTaskManager.RootTaskInfo t : tasks) {
                final ComponentName c = t.baseActivity != null ? t.baseActivity : t.topActivity;
                if (c == null || t.topActivity == null) continue;
                final int type = t.getActivityType();
                if (type == WindowConfiguration.ACTIVITY_TYPE_HOME
                        || type == WindowConfiguration.ACTIVITY_TYPE_RECENTS) {
                    continue;
                }
                final String pkg = c.getPackageName();
                if (self.equals(pkg)) continue;
                if (allPkgs != null) allPkgs.add(pkg);
                if (first == null && (!visibleOnly || t.isVisible())) first = new TaskRef(pkg, t.taskId);
                if (first != null && allPkgs == null) break;
            }
        } catch (Throwable e) {
            Log.w(TAG, "tasks of display " + display + " unreadable", e);
        }
        return first;
    }

    /** Every root task of an app, on any display: {task id, display id}, or null when none runs. */
    int[] findTask(String pkg) {
        final DisplayManager dm = mContext.getSystemService(DisplayManager.class);
        if (dm == null || pkg == null) return null;
        for (Display d : dm.getDisplays()) {
            try {
                final List<ActivityTaskManager.RootTaskInfo> tasks =
                        ActivityTaskManager.getService().getAllRootTaskInfosOnDisplay(d.getDisplayId());
                if (tasks == null) continue;
                for (ActivityTaskManager.RootTaskInfo t : tasks) {
                    final ComponentName c = t.baseActivity != null ? t.baseActivity : t.topActivity;
                    if (c != null && pkg.equals(c.getPackageName())) {
                        return new int[] {t.taskId, d.getDisplayId()};
                    }
                }
            } catch (Throwable e) {
                Log.w(TAG, "tasks of display " + d.getDisplayId() + " unreadable", e);
            }
        }
        return null;
    }

    /** An app's name as the launcher shows it; the package when it has none. */
    String label(String pkg) {
        final String known = mLabels.get(pkg);
        if (known != null) return known;
        String l = pkg;
        try {
            final ApplicationInfo ai = mPm.getApplicationInfo(pkg, 0);
            final CharSequence cs = mPm.getApplicationLabel(ai);
            if (cs != null && cs.length() > 0) l = cs.toString();
        } catch (PackageManager.NameNotFoundException | RuntimeException ignored) {
        }
        mLabels.put(pkg, l);
        return l;
    }

    /** The names follow the language: a change of it forgets them. */
    void forgetLabels() {
        mLabels.clear();
    }

    // ------------------------------------------------------------------ the tiles

    /** 0 stock, 1 powersave, 2 max. This only picks the existing mode. */
    static int perfState() {
        final String v = SystemProperties.get(PROP_PERF, "stock");
        if ("powersave".equals(v)) return 1;
        if ("max".equals(v)) return 2;
        return 0;
    }

    static void cyclePerf() {
        final String v = SystemProperties.get(PROP_PERF, "stock");
        SystemProperties.set(PROP_PERF, "stock".equals(v) ? "powersave" : "powersave".equals(v) ? "max" : "stock");
    }

    static boolean splitOn() {
        return propOn(PROP_SPLIT);
    }

    /** Split brightness off: one level for both panels again, the bottom keeps none of its own. */
    static void toggleSplit() {
        final boolean on = splitOn();
        SystemProperties.set(PROP_SPLIT, on ? "0" : "1");
        if (on) clearBottomLevel();
    }

    static void clearBottomLevel() {
        if (!SystemProperties.get(PROP_BOTTOM_LEVEL, "").isEmpty()) SystemProperties.set(PROP_BOTTOM_LEVEL, "");
    }

    static boolean fanTile() {
        return SystemProperties.getBoolean(PROP_FAN_TILE, false);
    }

    static boolean shaderHasCustom() {
        return !SystemProperties.get(PROP_SHADER_PRESET, "").isEmpty();
    }

    /** The shader in use (0 Off); the other spellings are ShaderControl's own. */
    static int shaderIndex() {
        if (!propOn(PROP_SHADER)) return 0;
        final String t = SystemProperties.get(PROP_SHADER_TYPE, "crt-simple");
        switch (t) {
            case "lcd3x": return 2;
            case "lcd-shader": case "lcdshader": case "lcd_shader": case "lcd": return 3;
            case "blur-fill": case "blurfill": case "blur_fill": return 4;
            default: return t.startsWith("custom") ? 5 : 1;
        }
    }

    static void applyShader(int idx) {
        if (idx <= 0) {
            SystemProperties.set(PROP_SHADER, "0");
            return;
        }
        if (idx == 5) {
            // keep the custom pipeline picked in ShaderControl, else take it from the preset
            if (!SystemProperties.get(PROP_SHADER_TYPE, "").startsWith("custom")) {
                final String p = SystemProperties.get(PROP_SHADER_PRESET, "");
                SystemProperties.set(PROP_SHADER_TYPE, p.endsWith(".glslp") ? "custom-gl" : "custom");
            }
        } else {
            SystemProperties.set(PROP_SHADER_TYPE, SHADER_TYPE[idx]);
        }
        SystemProperties.set(PROP_SHADER, "1");
    }

    /** The fan mode; unknown or missing is Auto, as in the quick settings tile. */
    static int fanIndex() {
        final String v = SystemProperties.get(PROP_FAN_MODE, "auto");
        for (int i = 0; i < FAN_MODE.length; i++) if (FAN_MODE[i].equals(v)) return i;
        return 0;
    }

    static void setFan(int idx) {
        SystemProperties.set(PROP_FAN_MODE, FAN_MODE[clamp(idx, 0, FAN_MODE.length - 1)]);
    }

    private static int sOverdrive = -1;

    /** The console's vendor ships overdrive profiles (asked once: it does not change while running). */
    static boolean hasOverdrive() {
        if (sOverdrive < 0) sOverdrive = new File(OVERDRIVE_CONF).canRead() ? 1 : 0;
        return sOverdrive == 1;
    }

    /** The player's switch, the vendor's default while nothing was chosen. */
    static boolean overdriveOn() {
        String v = SystemProperties.get(PROP_OVERDRIVE, "");
        if (v.isEmpty()) v = SystemProperties.get(PROP_OVERDRIVE_DEFAULT, "0");
        try {
            return Integer.parseInt(v.trim()) != 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static void toggleOverdrive() {
        SystemProperties.set(PROP_OVERDRIVE, overdriveOn() ? "0" : "1");
    }

    /** The console's vendor strobes the backlight. */
    static boolean hasBfi() {
        return "vendor".equals(SystemProperties.get("ro.gammaos.bfi.backend", ""));
    }

    /** persist.gammaos.bfi.enable is "true" or "false" (an older "1" counts too). */
    static boolean bfiOn() {
        final String v = SystemProperties.get(PROP_BFI, "false");
        return "true".equals(v) || "1".equals(v);
    }

    /** The dark share of each frame: 25, 50 or 75. */
    static int bfiLevel() {
        final int lv = SystemProperties.getInt(PROP_BFI_LEVEL, 50);
        return lv <= 25 ? 25 : lv >= 75 ? 75 : 50;
    }

    /** The strobe on or off; its level stays as it was chosen in GammaOS Toolbox. */
    static void toggleBfi() {
        SystemProperties.set(PROP_BFI, bfiOn() ? "false" : "true");
    }

    static boolean propOn(String prop) {
        return SystemProperties.getInt(prop, 0) != 0;
    }

    static void toggleProp(String prop) {
        SystemProperties.set(prop, propOn(prop) ? "0" : "1");
    }

    void toggleWifi() {
        final boolean on = !wifiOn;
        wifiOn = on;
        if (mWifi != null) mWifi.setWifiEnabled(on);
    }

    // ------------------------------------------------------------------ sysfs

    static String readLine(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path), 256)) {
            return r.readLine();
        } catch (IOException e) {
            return null;
        }
    }

    static int readInt(String path, int def) {
        final String s = readLine(path);
        if (s == null) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    static long readLong(String path, long def) {
        final String s = readLine(path);
        if (s == null) return def;
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    static boolean writeInt(String path, int v) {
        try (FileOutputStream o = new FileOutputStream(path)) {
            o.write(Integer.toString(v).getBytes(StandardCharsets.US_ASCII));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
