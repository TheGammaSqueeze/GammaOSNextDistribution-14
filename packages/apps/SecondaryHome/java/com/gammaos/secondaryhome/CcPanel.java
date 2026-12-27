package com.gammaos.secondaryhome;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.ActivityTaskManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Point;
import android.graphics.drawable.Drawable;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.WindowManagerGlobal;
import android.view.animation.LinearInterpolator;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.window.ScreenCapture;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The Control Centre itself: four pages (the dashboard, the apps to open on this screen, the
 * screen options, the buttons) over the GammaOS field, the bottom screen's sleep (the same 0.6 s
 * backlight fade as the home, from the Sleep tile or after the idle time), and the actions the
 * pages ask for.
 *
 * It is a plain view so that two hosts can show it: the secondary home activity, when nothing
 * else runs on the bottom panel, and {@link OverlayService}, which floats it over a running app
 * in a window, so that app is never paused (an activity over it would pause it: SmartTube stopped
 * its video every time the centre came up).
 */
final class CcPanel extends FrameLayout implements CcPage.Host {
    private static final String TAG = "SecondaryHome";

    /** What the host does for the panel. */
    interface Shell {
        /** Starts an app on this panel's display. */
        void startOnOwnDisplay(Intent intent);
        /** An app was started from the grid: an overlay host steps aside. */
        void onAppStarted();
        /** The overlay goes away (Back to app, its app closed or gone). No-op for the activity. */
        void hideOverlay();
    }

    static final int PAGE_DASHBOARD = 0, PAGE_APPS = 1, PAGE_OPTIONS = 2, PAGE_BUTTONS = 3;

    private static final long POLL_MS = 500;
    private static final long LOOK_MS = 2000;
    private static final long SLEEP_FADE_MS = 600;
    private static final long DOUBLE_TAP_MS = 450;
    private static final long PRESENT_WATCH_MS = 1000;
    private static final long FADE_IN_MS = 450;
    private static final long SUMMON_MS = 280;
    /** The bottom level a Sleep screen dimmed from, kept where a dead process cannot lose it. */
    static final String PROP_SLEEP_LEVEL = "sys.gammaos.cc.sleep_level";
    private static final String PROP_TEST = "sys.gammaos.nano.cc.test";

    private final Context mCtx;
    private final Shell mShell;
    private final boolean mOverlayHost;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final HandlerThread mWorkThread;
    private final Handler mWork;
    private boolean mResumed;
    /** Read on the worker too. */
    private volatile boolean mPolling, mDestroyed;

    private final CcState mState;
    private final CcLook mLook = new CcLook();
    private final CcBackdrop mBackdrop;
    private final CcPager mPager;
    private final DashboardView mDashboard;
    private final AppsView mAppsPage;
    private final OptionsView mOptions;
    private final ButtonsView mButtons;

    private volatile List<AppEntry> mApps = Collections.emptyList();
    private volatile int mAppsVersion;
    private volatile boolean mLoading;
    private long mLookMs;
    private String mTestSeen;

    // ---- the bottom screen's sleep (the home's ccBeginSleep, ccUpdateSleep, ccRestoreBacklightIfSlept)
    private boolean mSleeping;          // where it is going: asleep, or dimming there
    private float mRamp = 1f;           // 1 lit, 0 dark
    private int mSleepFromBri;          // the level a wake comes back to (0: not known yet)
    private ValueAnimator mFade;
    private long mLastTouchMs;
    private long mWakeTapMs;
    private boolean mConsumeGesture;

    // ---- an overlay remembers the app it was called over and goes when that app goes
    private String mOverPkg;

    CcPanel(Context ctx, int ownDisplay, boolean overlayHost, Shell shell) {
        super(ctx);
        mCtx = ctx;
        mShell = shell;
        mOverlayHost = overlayHost;
        mState = new CcState(ctx, ownDisplay, CcState.contentFor(ctx, ownDisplay));
        mWorkThread = new HandlerThread("SecondaryHome-cc");
        mWorkThread.start();
        mWork = new Handler(mWorkThread.getLooper());

        // the page's scale from the panel before the first layout, so the icons load at their size
        final Display d = ctx.getSystemService(DisplayManager.class).getDisplay(ownDisplay);
        if (d != null) {
            final Point p = new Point();
            d.getRealSize(p);
            mLook.layout(p.x, p.y);
        }
        mLook.setFontScale(ctx.getResources().getConfiguration().fontScale);

        mBackdrop = new CcBackdrop(this::onBackdropReady);
        mPager = new CcPager(ctx, mLook, mBackdrop);
        mDashboard = new DashboardView(ctx, this);
        mAppsPage = new AppsView(ctx, this);
        mOptions = new OptionsView(ctx, this);
        mButtons = new ButtonsView(ctx, this);
        mPager.addView(mDashboard);
        mPager.addView(mAppsPage);
        mPager.addView(mOptions);
        mPager.addView(mButtons);
        mPager.setListener(page -> {
            mDashboard.reset();
            mAppsPage.reset();
            current().tick();
        });
        addView(mPager, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // the first reading before the first frame: no empty sliders, no context missing
        try {
            mState.poll();
            mState.readContext(mOverlayHost);
        } catch (Throwable t) {
            Log.w(TAG, "first reading failed", t);
        }
        if (mOverlayHost) {
            final CcState.Ctx c = mState.ctx;
            mOverPkg = c.bottomPkg != null ? c.bottomPkg : !c.presenting.isEmpty() ? c.presenting : null;
        }
        mTestSeen = SystemProperties.get(PROP_TEST, "");
        loadApps();
    }

    // ------------------------------------------------------------------ host life

    void resume() {
        if (mDestroyed) return;
        mResumed = true;
        mLastTouchMs = SystemClock.uptimeMillis();   // a centre just shown never sleeps at once
        refreshLook();
        startPolling();
        loadApps();
        current().tick();
    }

    void pause() {
        mResumed = false;
        stopPolling();
        mPager.closeSheet();
        mDashboard.reset();
        // whoever has this panel next must not get a dark backlight
        restoreBacklightIfSlept();
    }

    void destroy() {
        if (mDestroyed) return;
        mDestroyed = true;
        mResumed = false;
        restoreBacklightIfSlept();
        stopPolling();
        mPager.closeSheet();
        mMain.removeCallbacksAndMessages(null);
        // an action already asked for (a task moved, an app closed) still runs, then the thread ends
        mWorkThread.quitSafely();
        mBackdrop.release();
    }

    /** HOME pressed on this display: the dashboard, as in the home. */
    void showDashboard() {
        mPager.closeSheet();
        mPager.setPage(PAGE_DASHBOARD, true);
    }

    /**
     * The panel comes up: from black over 0.45 s when it is the resting home, rising 6 % of the
     * height over 280 ms when it is called over an app. Nothing moves with Reduce Motion.
     */
    void enter(boolean summon) {
        mPager.animate().cancel();
        if (mLook.col.reduceMotion) {
            mPager.setAlpha(1f);
            mPager.setTranslationY(0f);
            return;
        }
        mPager.setAlpha(0f);
        if (summon) {
            mPager.setTranslationY(.06f * mLook.uh * mLook.s);
            mPager.animate().alpha(1f).translationY(0f).setDuration(SUMMON_MS)
                    .setInterpolator(t -> 1f - (1f - t) * (1f - t) * (1f - t)).start();
        } else {
            mPager.setTranslationY(0f);
            mPager.animate().alpha(1f).setDuration(FADE_IN_MS)
                    .setInterpolator(t -> t * t * (3f - 2f * t)).start();
        }
    }

    /** The language or the font size changed (the overlay; the activity is made again instead). */
    void onConfig(Configuration c) {
        boolean redo = CcText.setLocale(c.getLocales().get(0));
        mLook.setFontScale(c.fontScale);
        if (redo) mState.forgetLabels();
        redoAll();
        if (redo) loadApps();
    }

    private CcPage current() {
        switch (mPager.page()) {
            case PAGE_APPS: return mAppsPage;
            case PAGE_OPTIONS: return mOptions;
            case PAGE_BUTTONS: return mButtons;
            default: return mDashboard;
        }
    }

    private void redoAll() {
        mDashboard.redo();
        mAppsPage.redo();
        mOptions.redo();
        mButtons.redo();
        mPager.invalidate();
    }

    private void onBackdropReady() {
        mPager.invalidate();
    }

    /** The colours and reading options, read again on resume and every 2 s. */
    private void refreshLook() {
        mLookMs = SystemClock.uptimeMillis();
        final CcColour now = CcColour.read();
        if (!now.same(mLook.col)) {
            mLook.col = now;
            redoAll();
        }
    }

    // ------------------------------------------------------------------ the poll

    private final Runnable mPollTick = new Runnable() {
        @Override
        public void run() {
            try {
                mState.poll();
                mState.readContext(mOverlayHost);
            } catch (Throwable t) {
                Log.w(TAG, "poll failed", t);
            }
            final String test = SystemProperties.get(PROP_TEST, "");
            mMain.postAtTime(() -> onTick(test), TICK_TOKEN, SystemClock.uptimeMillis());
            if (mPolling) mWork.postDelayed(this, POLL_MS);
        }
    };

    private void onTick(String test) {
        if (!mResumed || mDestroyed) return;
        if (!test.equals(mTestSeen)) {
            mTestSeen = test;
            applyTest(test);
        }
        final CcState.Ctx c = mState.ctx;
        if (mOverlayHost) {
            // gone with the app it was called over, or out of the keyboard's way
            if (mOverPkg != null && !mOverPkg.equals(c.presenting) && !c.ownPkgs.contains(mOverPkg)) {
                Log.i(TAG, "overlay: " + mOverPkg + " left display " + mState.ownDisplay);
                mShell.hideOverlay();
                return;
            }
            if (mState.ownDisplay == Display.DEFAULT_DISPLAY
                    && "1".equals(SystemProperties.get("sys.gammaos.nano.ime_visible", "0"))) {
                Log.i(TAG, "overlay: the keyboard is up on display 0");
                mShell.hideOverlay();
                return;
            }
        }
        // idle sleep as in the home (awake, the time passed); never while an app presents over the
        // resting home, the panel is that app's then
        final long now = SystemClock.uptimeMillis();
        if (coveredByPresentation()) mLastTouchMs = now;
        final int idleMs = OptionsView.sleepTimeoutMs();
        if (idleMs > 0 && !mSleeping && now - mLastTouchMs >= idleMs) beginSleep();
        if (now - mLookMs >= LOOK_MS) refreshLook();
        current().tick();
    }

    private void startPolling() {
        if (mPolling || mDestroyed) return;
        mPolling = true;
        mWork.removeCallbacks(mPollTick);
        mWork.post(mPollTick);
    }

    private void stopPolling() {
        mPolling = false;
        mWork.removeCallbacks(mPollTick);
        mMain.removeCallbacksAndMessages(TICK_TOKEN);
    }

    private static final Object TICK_TOKEN = new Object();

    /** The resting home is not what the panel shows: an app presents over it. */
    private boolean coveredByPresentation() {
        return !mOverlayHost && !presentingApp().isEmpty();
    }

    private String presentingApp() {
        return SystemProperties.get("sys.gammaos.presentation." + mState.ownDisplay, "");
    }

    /**
     * The test hook, never persisted: "page=N", "picker=N" (1 shader, 2 fan, 0 closes),
     * "capture=N" (1 button, 2 combination, 0 closes), "scroll=N" (the grid to N units),
     * "apps=N" (the list repeated up to N entries). The same words as the home's.
     */
    private void applyTest(String v) {
        final int eq = v.indexOf('=');
        if (eq <= 0) return;
        final String key = v.substring(0, eq).trim();
        final int n;
        try {
            n = Integer.parseInt(v.substring(eq + 1).trim());
        } catch (NumberFormatException e) {
            return;
        }
        switch (key) {
            case "page":
                if (n >= 0 && n < mPager.getChildCount()) mPager.setPage(n, false);
                break;
            case "picker":
                if (n == 0) mPager.closeSheet();
                else if (n == PickerSheet.SHADER || n == PickerSheet.FAN) openPicker(n);
                break;
            case "capture":
                if (n == 0) mPager.closeSheet();
                else if (n == CaptureSheet.BUTTON || n == CaptureSheet.COMBINATION) openCapture(n);
                break;
            case "scroll":
                mAppsPage.scrollTo(n);
                break;
            case "apps":
                if (n > 0 && n <= 200) mAppsPage.repeatTo(n);
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------------------ the bottom screen's sleep

    @Override
    public boolean sleeping() {
        return mSleeping;
    }

    @Override
    public void toggleSleep() {
        if (mSleeping) wake();
        else beginSleep();
    }

    @Override
    public void brightnessMoved(int bottomLevel) {
        mSleepFromBri = bottomLevel;
    }

    /**
     * The level to come back to when the node itself reads 0 (the panel is off already): the last
     * one taken or set while it was lit, else the top panel's level on the bottom panel's scale,
     * else the dimmest lit level. Never a made-up middle or full level.
     */
    private int bottomLitLevel() {
        if (mSleepFromBri > 0) return mSleepFromBri;
        final int top = CcState.readInt(mState.blBri(false), 0);
        final int topMax = Math.max(1, CcState.readInt(mState.blMax(false), 255));
        final int botMax = Math.max(1, CcState.readInt(mState.blMax(true), 255));
        if (top > 0) return Math.max(1, Math.round((float) top * botMax / topMax));
        return 1;
    }

    private void beginSleep() {
        if (mSleeping) return;
        if (mRamp >= 1f) {
            // any lit level is kept as it is (a low one is a level, not "off")
            final int now = CcState.readInt(mState.blBri(true), 0);
            mSleepFromBri = now > 0 ? now : bottomLitLevel();
        }
        // kept outside this process: one that dies while the panel is dark gives it back lit
        SystemProperties.set(PROP_SLEEP_LEVEL, Integer.toString(bottomLitLevel()));
        mSleeping = true;
        mPager.closeSheet();
        mDashboard.reset();
        // the panel is dark: no readings while it sleeps, only the touch stays live
        fadeTo(0f, this::stopPolling);
        mDashboard.tick();
        if (!mOverlayHost) {
            mMain.removeCallbacks(mPresentWatch);
            mMain.postDelayed(mPresentWatch, PRESENT_WATCH_MS);
        }
    }

    private void wake() {
        if (!mSleeping) return;
        mSleeping = false;
        mMain.removeCallbacks(mPresentWatch);
        mLastTouchMs = SystemClock.uptimeMillis();
        if (mResumed) startPolling();
        fadeTo(1f, CcPanel::clearSleepLevel);
        mDashboard.tick();
    }

    private static void clearSleepLevel() {
        if (!SystemProperties.get(PROP_SLEEP_LEVEL, "").isEmpty()) SystemProperties.set(PROP_SLEEP_LEVEL, "");
    }

    private void fadeTo(float target, Runnable done) {
        if (mFade != null) mFade.cancel();
        final float from = mRamp;
        final int level = bottomLitLevel();
        if (mLook.col.reduceMotion || Math.abs(target - from) < 1e-3f) {
            mRamp = target;
            CcState.writeInt(mState.blBri(true), Math.round(level * mRamp));
            if (done != null) done.run();
            return;
        }
        final ValueAnimator a = ValueAnimator.ofFloat(from, target);
        a.setDuration((long) (SLEEP_FADE_MS * Math.abs(target - from)));
        a.setInterpolator(new LinearInterpolator());
        a.addUpdateListener(v -> {
            mRamp = (float) v.getAnimatedValue();
            CcState.writeInt(mState.blBri(true), Math.round(level * mRamp));
        });
        a.addListener(new AnimatorListenerAdapter() {
            private boolean mCancelled;

            @Override
            public void onAnimationCancel(Animator an) {
                mCancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator an) {
                if (!mCancelled && done != null) done.run();
            }
        });
        mFade = a;
        a.start();
    }

    /** Puts the bottom backlight back if it slept or was dimming, and ends the sleep. */
    private void restoreBacklightIfSlept() {
        if (!mSleeping && mRamp >= 1f) return;
        if (mFade != null) mFade.cancel();
        CcState.writeInt(mState.blBri(true), bottomLitLevel());
        clearSleepLevel();
        mSleeping = false;
        mRamp = 1f;
        mMain.removeCallbacks(mPresentWatch);
    }

    /**
     * At the start of the process: a panel that a dead process left dark is lit again, at the
     * level it had before Sleep screen dimmed it.
     */
    static void restoreAfterDeath() {
        final int level = SystemProperties.getInt(PROP_SLEEP_LEVEL, 0);
        if (level <= 0) return;
        CcState.writeInt(CcState.backlightDir(true) + "/brightness", level);
        clearSleepLevel();
        Log.i(TAG, "bottom backlight back to " + level + " after the process ended asleep");
    }

    // While the resting home sleeps no poll runs, so this light watch brings the backlight back the
    // moment a dual screen app starts presenting over the dark panel.
    private final Runnable mPresentWatch = new Runnable() {
        @Override
        public void run() {
            if (!mSleeping || mOverlayHost || mDestroyed) return;
            if (!presentingApp().isEmpty()) {
                wake();
                return;
            }
            mMain.postDelayed(this, PRESENT_WATCH_MS);
        }
    };

    // ------------------------------------------------------------------ input

    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        final long now = SystemClock.uptimeMillis();
        mLastTouchMs = now;   // any touch, held or moving, keeps the panel awake
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            mConsumeGesture = false;
            // A touch wakes the sleeping screen and goes no further. With Double Tap to Wake the
            // first tap only opens a 450 ms window and the second one wakes.
            if (mSleeping) {
                boolean wakeNow = true;
                if (OptionsView.doubleTapWake()) {
                    wakeNow = mWakeTapMs > 0 && now - mWakeTapMs <= DOUBLE_TAP_MS;
                    mWakeTapMs = wakeNow ? 0 : now;
                }
                mConsumeGesture = true;
                if (wakeNow) wake();
                return true;
            }
        }
        if (mConsumeGesture) return true;
        return super.dispatchTouchEvent(e);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        mLastTouchMs = SystemClock.uptimeMillis();
        if (mSleeping) {
            // any button wakes the panel; the press itself does nothing else
            if (e.getAction() == KeyEvent.ACTION_UP) wake();
            return true;
        }
        if (e.getAction() == KeyEvent.ACTION_DOWN && mPager.sheet() == null) {
            switch (e.getKeyCode()) {
                case KeyEvent.KEYCODE_BUTTON_L1:
                    mPager.setPage(mPager.page() - 1, true);
                    return true;
                case KeyEvent.KEYCODE_BUTTON_R1:
                    mPager.setPage(mPager.page() + 1, true);
                    return true;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(e);
    }

    // ------------------------------------------------------------------ what the pages ask for

    @Override
    public CcState state() {
        return mState;
    }

    @Override
    public CcLook look() {
        return mLook;
    }

    @Override
    public boolean overlayHost() {
        return mOverlayHost;
    }

    @Override
    public void openPicker(int which) {
        mPager.showSheet(new PickerSheet(which));
    }

    @Override
    public void openCapture(int which) {
        mPager.showSheet(new CaptureSheet(which));
    }

    /**
     * The exit pill. An app on this screen is closed here; the app on the other screen is left
     * through the framework, the way a held Back leaves it (PhoneWindowManager.gammaCcExitApp): a
     * RetroArch or DraStic game saves its state first, an app kept in the background stays alive.
     */
    @Override
    public void exitApp() {
        if (mState.ctx.bottomPkg != null) {
            closeBottomApp();
            return;
        }
        Log.i(TAG, "control centre: Exit app");
        SystemProperties.set("sys.gammaos.nano.cc.exit_app", "1");
        mLastTouchMs = SystemClock.uptimeMillis();
    }

    /**
     * Close app: the app shown on this screen when the pill was pressed. Looked for again first,
     * and nothing happens when it has gone meanwhile. Its tasks here go; the app is stopped unless
     * it also has a task on the other screen (that would take the other screen's app with it).
     */
    @Override
    public void closeBottomApp() {
        final String shown = mState.ctx.bottomPkg;
        if (shown == null) return;
        mLastTouchMs = SystemClock.uptimeMillis();
        mWork.post(() -> {
            try {
                mState.readContext(mOverlayHost);
            } catch (Throwable t) {
                Log.w(TAG, "context unreadable", t);
                return;
            }
            final CcState.Ctx c = mState.ctx;
            if (!shown.equals(c.bottomPkg) && !c.ownPkgs.contains(shown)) {
                Log.i(TAG, "close app: " + shown + " has gone already");
                return;
            }
            Log.i(TAG, "close app: " + shown + " on display " + mState.ownDisplay);
            boolean elsewhere = false;
            try {
                for (ActivityTaskManager.RootTaskInfo t : ActivityTaskManager.getService()
                        .getAllRootTaskInfosOnDisplay(mState.contentDisplay)) {
                    final ComponentName b = t.baseActivity != null ? t.baseActivity : t.topActivity;
                    if (b != null && shown.equals(b.getPackageName())) elsewhere = true;
                }
                for (ActivityTaskManager.RootTaskInfo t : ActivityTaskManager.getService()
                        .getAllRootTaskInfosOnDisplay(mState.ownDisplay)) {
                    final ComponentName b = t.baseActivity != null ? t.baseActivity : t.topActivity;
                    if (b != null && shown.equals(b.getPackageName())) {
                        ActivityTaskManager.getService().removeTask(t.taskId);
                    }
                }
                if (!elsewhere && !"android".equals(shown) && !"com.android.systemui".equals(shown)) {
                    mCtx.getSystemService(ActivityManager.class).forceStopPackage(shown);
                }
            } catch (Throwable t) {
                Log.w(TAG, "close app " + shown + " failed", t);
            }
            mMain.post(() -> {
                // (a panel gone meanwhile must not hide an overlay shown since)
                if (mDestroyed) return;
                if (mOverlayHost) mShell.hideOverlay();
                else current().tick();
            });
        });
    }

    /**
     * Back to app: the overlay steps aside; the resting home brings the app behind it on this
     * screen back to the front.
     */
    @Override
    public void backToApp() {
        if (mOverlayHost) {
            mShell.hideOverlay();
            return;
        }
        final CcState.Ctx c = mState.ctx;
        if (c.bottomPkg == null || c.bottomTask < 0) return;
        restoreBacklightIfSlept();
        final int task = c.bottomTask, display = mState.ownDisplay;
        mWork.post(() -> {
            try {
                final ActivityOptions o = ActivityOptions.makeBasic();
                o.setLaunchDisplayId(display);
                ActivityTaskManager.getService().moveTaskToFront(null, mCtx.getPackageName(), task, 0,
                        o.toBundle());
            } catch (Throwable t) {
                Log.w(TAG, "task " + task + " to the front failed", t);
            }
        });
    }

    /**
     * Dual Screen Mode for the app that runs: in the primary list it opens on the default display
     * and may put a screen of its own on the other one. Its task moves at once, to the default
     * display when switched on, back to the top panel (when launches are routed there) when off.
     * Switched on, the bottom panel is the app's: the overlay steps aside and the panel is lit.
     */
    @Override
    public void toggleDualMode() {
        final String app = mState.ctx.dualApp;
        if (app == null) return;
        final boolean on = !CcPkgList.has(CcPkgList.PRIMARY, app);
        CcPkgList.set(CcPkgList.PRIMARY, app, on);
        Log.i(TAG, "control centre: Dual Screen Mode " + (on ? "on" : "off") + " for " + app);
        final int primaryPort = SystemProperties.getInt("persist.gammaos.nano.primary_display", 0);
        final int target = on ? Display.DEFAULT_DISPLAY
                : (primaryPort > 0 ? CcState.topDisplay(mCtx) : Display.DEFAULT_DISPLAY);
        mWork.post(() -> {
            final int[] task = mState.findTask(app);
            if (task == null || task[1] == target) return;
            try {
                ActivityTaskManager.getService().moveRootTaskToDisplay(task[0], target);
                Log.i(TAG, "control centre: " + app + " moved from display " + task[1] + " to " + target);
            } catch (Throwable t) {
                Log.w(TAG, "moving " + app + " to display " + target + " failed", t);
            }
        });
        if (on) {
            restoreBacklightIfSlept();
            if (mOverlayHost) mShell.hideOverlay();
        }
        mOptions.tick();
    }

    /** The other screen (where the game is), not this one, into Pictures/Screenshots. */
    @Override
    public void screenshot() {
        final int display = mState.contentDisplay;
        new Thread(() -> {
            boolean ok = false;
            try {
                final ScreenCapture.SynchronousScreenCaptureListener l = ScreenCapture.createSyncCaptureListener();
                WindowManagerGlobal.getWindowManagerService().captureDisplay(display, null, l);
                final ScreenCapture.ScreenshotHardwareBuffer buf = l.getBuffer();
                if (buf != null) {
                    final Bitmap hw = buf.asBitmap();
                    final Bitmap bmp = hw.copy(Bitmap.Config.ARGB_8888, false);
                    hw.recycle();
                    ok = savePng(bmp);
                    bmp.recycle();
                }
            } catch (Throwable t) {
                Log.w(TAG, "screenshot of display " + display + " failed", t);
            }
            final boolean saved = ok;
            mMain.post(() -> Toast.makeText(mCtx, CcText.tr(saved ? "Screenshot saved to Pictures/Screenshots"
                    : "Screenshot failed"), Toast.LENGTH_SHORT).show());
        }, "SecondaryHome-shot").start();
    }

    private boolean savePng(Bitmap bmp) throws Exception {
        final String name = "Screenshot_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(new Date()) + ".png";
        final ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Screenshots");
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        final ContentResolver cr = mCtx.getContentResolver();
        final Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) return false;
        try (OutputStream o = cr.openOutputStream(uri)) {
            if (o == null || !bmp.compress(Bitmap.CompressFormat.PNG, 100, o)) {
                cr.delete(uri, null, null);
                return false;
            }
        }
        v.clear();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(uri, v, null, null);
        return true;
    }

    // ------------------------------------------------------------------ the apps

    @Override
    public List<AppEntry> apps() {
        return mApps;
    }

    @Override
    public int appsVersion() {
        return mAppsVersion;
    }

    /** The apps with a launcher entry, sorted by name, loaded off the UI thread. Stopped apps stay listed. */
    private void loadApps() {
        if (mLoading || mDestroyed) return;
        mLoading = true;
        final int iconPx = Math.max(16, Math.round(64 * mLook.s));
        new Thread(() -> {
            List<AppEntry> loaded;
            try {
                loaded = queryLaunchers(iconPx);
            } catch (Throwable t) {
                Log.w(TAG, "app list unreadable", t);
                loaded = null;
            }
            final List<AppEntry> result = loaded;
            mMain.post(() -> {
                mLoading = false;
                if (result == null || mDestroyed) return;
                if (!sameApps(mApps, result)) {
                    mApps = Collections.unmodifiableList(result);
                    mAppsVersion++;
                    mAppsPage.listChanged();
                }
            });
        }, "SecondaryHome-apps").start();
    }

    private static boolean sameApps(List<AppEntry> a, List<AppEntry> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            final AppEntry x = a.get(i), y = b.get(i);
            if (!x.pkg.equals(y.pkg) || !x.activity.equals(y.activity) || !x.label.equals(y.label)) return false;
            if ((x.icon == null) != (y.icon == null)) return false;
            if (x.icon != null && x.icon.getWidth() != y.icon.getWidth()) return false;
        }
        return true;
    }

    private List<AppEntry> queryLaunchers(int iconPx) {
        final List<AppEntry> out = new ArrayList<>();
        final PackageManager pm = mCtx.getPackageManager();
        final Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        final List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
        if (ris == null) return out;
        final String self = mCtx.getPackageName();
        for (ResolveInfo ri : ris) {
            if (ri.activityInfo == null) continue;
            final String pkg = ri.activityInfo.packageName;
            if (self.equals(pkg)) continue;
            final CharSequence lc = ri.loadLabel(pm);
            final String label = lc != null ? lc.toString() : pkg;
            Bitmap icon = null;
            try {
                final Drawable d = ri.loadIcon(pm);
                if (d != null) {
                    icon = Bitmap.createBitmap(iconPx, iconPx, Bitmap.Config.ARGB_8888);
                    final Canvas c = new Canvas(icon);
                    d.setBounds(0, 0, iconPx, iconPx);
                    d.draw(c);
                    icon.prepareToDraw();
                }
            } catch (Throwable t) {
                icon = null;
            }
            out.add(new AppEntry(label, pkg, ri.activityInfo.name, icon));
        }
        Collections.sort(out, (x, y) -> x.label.compareToIgnoreCase(y.label));
        return out;
    }

    @Override
    public void launch(AppEntry e) {
        mLastTouchMs = SystemClock.uptimeMillis();
        try {
            final Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_LAUNCHER);
            i.setComponent(new ComponentName(e.pkg, e.activity));
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            mShell.startOnOwnDisplay(i);
            mShell.onAppStarted();
        } catch (Throwable t) {
            Log.w(TAG, "could not open " + e.pkg, t);
            Toast.makeText(mCtx, CcText.trf("Could not open %s", e.label), Toast.LENGTH_SHORT).show();
        }
    }
}
