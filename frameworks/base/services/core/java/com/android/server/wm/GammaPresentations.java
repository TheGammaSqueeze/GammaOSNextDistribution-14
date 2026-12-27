/*
 * Copyright (C) 2026 GammaOS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.wm;

import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.WindowManager.LayoutParams.TYPE_PRESENTATION;
import static android.view.WindowManager.LayoutParams.TYPE_PRIVATE_PRESENTATION;

import android.os.SystemProperties;
import android.util.ArraySet;
import android.util.Slog;
import android.util.SparseArray;
import android.view.View;

import java.util.ArrayList;

/**
 * GammaOS: the windows dual screen apps (drastic, seedless DS, ...) present on a second panel,
 * above the home activity resting there.
 *
 * <p>Two things follow from them. A presentation is hidden while its app has no visible activity,
 * or the app would leave its last frame on the panel until it is force stopped. And the app that
 * presents is published as sys.gammaos.presentation.&lt;displayId&gt; (its package, empty for none):
 * the home underneath stays resumed and cannot tell otherwise, and the mode button needs it too.
 *
 * <p>The published value is a settled one. An app may take its panel down and put it back several
 * times a second, and the readers would dim the panel, swap their tiles and change what the mode
 * button does in step with it. So a new owner is published at once, and "none" only after the
 * panel has been free for a moment.
 *
 * <p>Everything here is guarded by the window manager's global lock.
 */
final class GammaPresentations {
    private static final String TAG = "WindowManager";

    private static final String PROPERTY = "sys.gammaos.presentation.";
    /** The longest value a system property takes; a package name may be longer. */
    private static final int PROPERTY_VALUE_MAX = 91;

    /** How long a panel has to be free of presentations before "none" is published. */
    private static final long FREE_AFTER_MS = 1000;

    private static final class Panel {
        final int displayId;
        /** In the order they were added, so the last one is on top. */
        final ArrayList<WindowState> windows = new ArrayList<>();
        String published = "";
        /** Waiting to publish "none"; null when it is not. */
        Runnable freeing;

        Panel(int displayId) {
            this.displayId = displayId;
        }
    }

    private final WindowManagerService mService;
    private final SparseArray<Panel> mPanels = new SparseArray<>();
    private boolean mEvaluationPosted;

    GammaPresentations(WindowManagerService service) {
        mService = service;
    }

    private static boolean isPresentation(WindowState win) {
        return win.mAttrs.type == TYPE_PRESENTATION || win.mAttrs.type == TYPE_PRIVATE_PRESENTATION;
    }

    /** What was published before system_server restarted is nobody's any more. */
    void onDisplayAdded(int displayId) {
        final String property = PROPERTY + displayId;
        if (displayId != DEFAULT_DISPLAY && !SystemProperties.get(property, "").isEmpty()) {
            SystemProperties.set(property, "");
        }
    }

    void onWindowAdded(WindowState win) {
        final int displayId = win.getDisplayId();
        if (!isPresentation(win) || displayId == DEFAULT_DISPLAY) return;
        Panel panel = mPanels.get(displayId);
        if (panel == null) {
            panel = new Panel(displayId);
            mPanels.put(displayId, panel);
        }
        panel.windows.add(win);
        // Not left to the evaluation: an app already in the background would flash its panel.
        win.setGammaPresentationHidden(!uidHasVisibleActivity(win.getOwningUid()));
    }

    void onWindowRemoved(WindowState win) {
        // The window may have lost its display by now, so it is looked for on all of them.
        for (int i = mPanels.size() - 1; i >= 0; i--) {
            final Panel panel = mPanels.valueAt(i);
            if (!panel.windows.remove(win)) continue;
            // An app that is gone puts nothing back, so there is nothing to wait for.
            publish(panel, !win.mClient.asBinder().isBinderAlive());
        }
    }

    /**
     * The window's app died (its session's binder): its panel is free from now, without the wait
     * a living app gets, even while the window still runs its exit animation.
     */
    void onClientDied(WindowState win) {
        if (!isPresentation(win)) return;
        for (int i = mPanels.size() - 1; i >= 0; i--) {
            final Panel panel = mPanels.valueAt(i);
            if (panel.windows.remove(win)) publish(panel, true /* now */);
        }
    }

    /** The window drew its first frame, or its app shows or hides it. */
    void onWindowChanged(WindowState win) {
        if (isPresentation(win)) postEvaluation();
    }

    /**
     * A process gained its first visible activity or lost its last one. This comes from the middle
     * of computing the process' state, and hiding a window may move the focus: not from here.
     */
    void onProcessVisibilityChanged() {
        postEvaluation();
    }

    private void postEvaluation() {
        if (mEvaluationPosted || !hasWindows()) return;
        mEvaluationPosted = true;
        mService.mH.post(() -> {
            synchronized (mService.mGlobalLock) {
                mEvaluationPosted = false;
                evaluate();
            }
        });
    }

    private boolean hasWindows() {
        for (int i = mPanels.size() - 1; i >= 0; i--) {
            if (!mPanels.valueAt(i).windows.isEmpty()) return true;
        }
        return false;
    }

    private void evaluate() {
        boolean changed = false;
        for (int i = mPanels.size() - 1; i >= 0; i--) {
            final Panel panel = mPanels.valueAt(i);
            for (int j = panel.windows.size() - 1; j >= 0; j--) {
                final WindowState win = panel.windows.get(j);
                final boolean hidden = !uidHasVisibleActivity(win.getOwningUid());
                if (win.isGammaPresentationHidden() == hidden) continue;
                win.setGammaPresentationHidden(hidden);
                changed = true;
                Slog.i(TAG, "GammaOS: presentation of " + win.getOwningPackage() + " on display "
                        + panel.displayId + (hidden ? " hidden" : " shown"));
            }
            publish(panel, false /* now */);
        }
        if (changed) {
            mService.mWindowsChanged = true;
            mService.requestTraversal();
        }
    }

    /**
     * Whether any process of the app shows an activity: the one that presents need not be the one
     * with the activity. An app without a known process is left alone.
     */
    private boolean uidHasVisibleActivity(int uid) {
        final ArraySet<WindowProcessController> processes =
                mService.mAtmService.mProcessMap.getProcesses(uid);
        if (processes == null || processes.isEmpty()) return true;
        for (int i = processes.size() - 1; i >= 0; i--) {
            if (processes.valueAt(i).hasAnyVisibleActivity()) return true;
        }
        return false;
    }

    /** The app whose presentation is seen on the panel, empty for none. */
    private static String ownerOf(Panel panel) {
        for (int i = panel.windows.size() - 1; i >= 0; i--) {
            final WindowState win = panel.windows.get(i);
            if (win.isGammaPresentationHidden() || win.mViewVisibility != View.VISIBLE) continue;
            // From its first frame on; before that the panel still shows what is underneath.
            if (win.mWinAnimator.mDrawState < WindowStateAnimator.COMMIT_DRAW_PENDING) continue;
            final String pkg = win.getOwningPackage();
            if (pkg == null) continue;
            return pkg.length() <= PROPERTY_VALUE_MAX ? pkg : pkg.substring(0, PROPERTY_VALUE_MAX);
        }
        return "";
    }

    private void publish(Panel panel, boolean now) {
        final String owner = ownerOf(panel);
        if (owner.isEmpty() && !now && !panel.published.isEmpty()) {
            if (panel.freeing == null) {
                panel.freeing = () -> {
                    synchronized (mService.mGlobalLock) {
                        // Taken off the queue too late, or replaced by a newer one.
                        if (panel.freeing == null) return;
                        panel.freeing = null;
                        set(panel, ownerOf(panel));
                    }
                };
                mService.mH.postDelayed(panel.freeing, FREE_AFTER_MS);
            }
            return;
        }
        if (panel.freeing != null) {
            mService.mH.removeCallbacks(panel.freeing);
            panel.freeing = null;
        }
        set(panel, owner);
    }

    private void set(Panel panel, String owner) {
        if (!owner.equals(panel.published)) {
            panel.published = owner;
            SystemProperties.set(PROPERTY + panel.displayId, owner);
            Slog.i(TAG, "GammaOS: presentation on display " + panel.displayId + ": "
                    + (owner.isEmpty() ? "none" : owner));
        }
        // Virtual displays come and go with an id of their own each time.
        if (panel.windows.isEmpty() && owner.isEmpty()) mPanels.remove(panel.displayId);
    }
}
