/*
 * Copyright (C) 2012 The Android Open Source Project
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

package com.android.server.display;

import static android.os.Trace.TRACE_TAG_WINDOW_MANAGER;
import static android.view.Display.Mode.INVALID_MODE_ID;

import static com.android.server.display.BrightnessMappingStrategy.INVALID_NITS;

import android.annotation.Nullable;
import android.app.ActivityThread;
import android.content.Context;
import android.content.res.Resources;
import android.hardware.display.DisplayManagerInternal.DisplayOffloadSession;
import android.hardware.sidekick.SidekickInternal;
import android.media.MediaDrm;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemProperties;
import android.os.Trace;
import android.util.DisplayUtils;
import android.util.LongSparseArray;
import android.util.Slog;
import android.os.HandlerThread;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.DisplayAddress;
import android.view.DisplayCutout;
import android.view.DisplayEventReceiver;
import android.view.DisplayShape;
import android.view.RoundedCorners;
import android.view.SurfaceControl;

import com.android.internal.R;
import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.display.BrightnessSynchronizer;
import com.android.internal.util.function.pooled.PooledLambda;
import com.android.server.LocalServices;
import com.android.server.display.feature.DisplayManagerFlags;
import com.android.server.display.mode.DisplayModeDirector;
import com.android.server.display.notifications.DisplayNotificationManager;
import com.android.server.lights.LightsManager;
import com.android.server.lights.LogicalLight;

import vendor.samsung.hardware.sysinput.V1_1.ISehSysInputDev;

import java.io.PrintWriter;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import android.database.ContentObserver;
import android.net.Uri;

/**
 * A display adapter for the local displays managed by SurfaceFlinger.
 * <p>
 * Display adapters are guarded by the {@link DisplayManagerService.SyncRoot} lock.
 * </p>
 */
final class LocalDisplayAdapter extends DisplayAdapter {
    private static final String TAG = "LocalDisplayAdapter";
    private static final boolean DEBUG = false;

    private static final String UNIQUE_ID_PREFIX = "local:";

    private static final String PROPERTY_EMULATOR_CIRCULAR = "ro.boot.emulator.circular";

    private final LongSparseArray<LocalDisplayDevice> mDevices = new LongSparseArray<>();

    private final Injector mInjector;

    private final SurfaceControlProxy mSurfaceControlProxy;

    // GammaOS: lazily initialized to avoid blocking on SF binder during boot
    private Boolean mIsBootDisplayModeSupported;

    private boolean isBootDisplayModeSupported() {
        if (mIsBootDisplayModeSupported == null) {
            mIsBootDisplayModeSupported = mSurfaceControlProxy.getBootDisplayModeSupport();
        }
        return mIsBootDisplayModeSupported;
    }

    private final DisplayNotificationManager mDisplayNotificationManager;

    private Context mOverlayContext;
 
    // GammaOS: master switch for display tweaks
    private static boolean isGammaTweaksEnabled() {
        return android.os.SystemProperties.getBoolean("persist.gammaos.display.tweaks", false);
    }

    // GammaOS: coordinate multi-internal display wake-ups. Followers wait until the primary is up.
    private final java.util.ArrayList<LocalDisplayDevice> mPendingFollowerOn = new java.util.ArrayList<>();
    private boolean mPrimaryReportedOn = false;

    // GammaOS: If primary ON signal takes too long, resume followers anyway.
    // Note: Called with SyncRoot held by callers.
    private void flushPendingFollowerOnLocked() {
        if (mPendingFollowerOn.isEmpty()) return;
        if (DEBUG) android.util.Slog.d(TAG, "Flushing deferred follower ON (" + mPendingFollowerOn.size() + ")");
        for (LocalDisplayDevice d : mPendingFollowerOn) {
            final java.lang.Runnable rr = d.requestDisplayStateLocked(
                    android.view.Display.STATE_ON,
                    android.os.PowerManager.BRIGHTNESS_INVALID_FLOAT,
                    android.os.PowerManager.BRIGHTNESS_INVALID_FLOAT,
                    /* displayOffloadSession */ null);
            if (rr != null) {
                try { rr.run(); } catch (Throwable ignored) {}
            }
        }
        mPendingFollowerOn.clear();
    }

    // Called with SyncRoot lock held.
    LocalDisplayAdapter(DisplayManagerService.SyncRoot syncRoot, Context context,
            Handler handler, Listener listener, DisplayManagerFlags flags,
            DisplayNotificationManager displayNotificationManager) {
        this(syncRoot, context, handler, listener, flags, displayNotificationManager,
                new Injector());
    }

    @VisibleForTesting
    LocalDisplayAdapter(DisplayManagerService.SyncRoot syncRoot, Context context, Handler handler,
            Listener listener, DisplayManagerFlags flags,
            DisplayNotificationManager displayNotificationManager,
            Injector injector) {
        super(syncRoot, context, handler, listener, TAG, flags);
        mDisplayNotificationManager = displayNotificationManager;
        mInjector = injector;
        mSurfaceControlProxy = mInjector.getSurfaceControlProxy();
        // GammaOS: defer getBootDisplayModeSupport() to avoid blocking on SF's main thread
        // during early boot. The call schedules work on SF's main thread via future.get(),
        // which stalls ~7s while SF processes initial display configuration.
        // The value is only needed later for mode changes, so lazy init is safe.
    }

    @Override
    public void registerLocked() {
        super.registerLocked();

        // GammaOS: Initialize split-brightness plumbing early so that toggles and secondary
        // overrides take effect immediately (even before the user touches the primary slider).
        BacklightAdapter.initGammaSplitBrightness();

        mInjector.setDisplayEventListenerLocked(getHandler().getLooper(),
                new LocalDisplayEventListener());

        for (long physicalDisplayId : mSurfaceControlProxy.getPhysicalDisplayIds()) {
            tryConnectDisplayLocked(physicalDisplayId);
        }
    }

    private void tryConnectDisplayLocked(long physicalDisplayId) {
        final IBinder displayToken =
                mSurfaceControlProxy.getPhysicalDisplayToken(physicalDisplayId);
        if (displayToken != null) {
            SurfaceControl.StaticDisplayInfo staticInfo =
                    mSurfaceControlProxy.getStaticDisplayInfo(physicalDisplayId);
            if (staticInfo == null) {
                Slog.w(TAG, "No valid static info found for display device " + physicalDisplayId);
                return;
            }
            SurfaceControl.DynamicDisplayInfo dynamicInfo =
                    mSurfaceControlProxy.getDynamicDisplayInfo(physicalDisplayId);
            if (dynamicInfo == null) {
                Slog.w(TAG, "No valid dynamic info found for display device " + physicalDisplayId);
                return;
            }
            if (dynamicInfo.supportedDisplayModes == null) {
                // There are no valid modes for this device, so we can't use it
                Slog.w(TAG, "No valid modes found for display device " + physicalDisplayId);
                return;
            }
            if (dynamicInfo.activeDisplayModeId < 0) {
                // There is no active mode, and for now we don't have the
                // policy to set one.
                Slog.w(TAG, "No valid active mode found for display device " + physicalDisplayId);
                return;
            }
            if (dynamicInfo.activeColorMode < 0) {
                // We failed to get the active color mode. We don't bail out here since on the next
                // configuration pass we'll go ahead and set it to whatever it was set to last (or
                // COLOR_MODE_NATIVE if this is the first configuration).
                Slog.w(TAG, "No valid active color mode for display device " + physicalDisplayId);
                dynamicInfo.activeColorMode = Display.COLOR_MODE_INVALID;
            }
            SurfaceControl.DesiredDisplayModeSpecs modeSpecs =
                    mSurfaceControlProxy.getDesiredDisplayModeSpecs(displayToken);
            LocalDisplayDevice device = mDevices.get(physicalDisplayId);
            if (device == null) {
                // Display was added.
                // GammaOS: On dual-internal-panel devices the hotplug order of the two
                // built-in connectors is not deterministic, so which panel is treated as
                // the primary (default display, non-mirror source) flips across reboots.
                // When persist.gammaos.primary_port is set, pin "first/primary" to the
                // panel on that physical port regardless of enumeration order; otherwise
                // fall back to stock enumeration-order behaviour.
                final int gammaPrimaryPort =
                        SystemProperties.getInt("persist.gammaos.primary_port", -1);
                final boolean isFirstDisplay;
                if (gammaPrimaryPort >= 0) {
                    final DisplayAddress.Physical gammaAddr =
                            DisplayAddress.fromPhysicalDisplayId(physicalDisplayId);
                    isFirstDisplay = gammaAddr != null
                            && gammaAddr.getPort() == gammaPrimaryPort;
                } else {
                    isFirstDisplay = mDevices.size() == 0;
                }
                device = new LocalDisplayDevice(displayToken, physicalDisplayId, staticInfo,
                        dynamicInfo, modeSpecs, isFirstDisplay);
                mDevices.put(physicalDisplayId, device);
                sendDisplayDeviceEventLocked(device, DISPLAY_DEVICE_EVENT_ADDED);
                // GammaOS: wake up SF early (if supported) and prime the display ON fast.
                if (isGammaTweaksEnabled()) { maybeEarlyWakeUpSurfaceFlinger(); }
                if (isGammaTweaksEnabled()) { maybePrimeDisplayOnHotplugLocked(device); }
            } else if (device.updateDisplayPropertiesLocked(staticInfo, dynamicInfo,
                    modeSpecs)) {
                sendDisplayDeviceEventLocked(device, DISPLAY_DEVICE_EVENT_CHANGED);
                // GammaOS: on property changes, also ensure it comes back promptly.
                if (isGammaTweaksEnabled()) { maybeEarlyWakeUpSurfaceFlinger(); }
                if (isGammaTweaksEnabled()) { maybePrimeDisplayOnHotplugLocked(device); }
            }
        } else {
            // The display is no longer available. Ignore the attempt to add it.
            // If it was connected but has already been disconnected, we'll get a
            // disconnect event that will remove it from mDevices.
        }
    }

    private void tryDisconnectDisplayLocked(long physicalDisplayId) {
        LocalDisplayDevice device = mDevices.get(physicalDisplayId);
        if (device != null) {
            // Display was removed.
            mDevices.remove(physicalDisplayId);
            sendDisplayDeviceEventLocked(device, DISPLAY_DEVICE_EVENT_REMOVED);
        }
    }

    static int getPowerModeForState(int state) {
        switch (state) {
            case Display.STATE_OFF:
                return SurfaceControl.POWER_MODE_OFF;
            case Display.STATE_DOZE:
                return SurfaceControl.POWER_MODE_DOZE;
            case Display.STATE_DOZE_SUSPEND:
                return SurfaceControl.POWER_MODE_DOZE_SUSPEND;
            case Display.STATE_ON_SUSPEND:
                return SurfaceControl.POWER_MODE_ON_SUSPEND;
            default:
                return SurfaceControl.POWER_MODE_NORMAL;
        }
    }

    // --- GammaOS: small helper to safely poke SF on hotplug without hard-coding API ---
    private static void maybeEarlyWakeUpSurfaceFlinger() {
        // Some platform branches expose SurfaceControl.earlyWakeUp(), others don't.
        // Use reflection so this compiles regardless of API availability.
        try {
            final java.lang.reflect.Method m =
                    android.view.SurfaceControl.class.getMethod("earlyWakeUp");
            m.invoke(null /* static */);
        } catch (NoSuchMethodException ignored) {
            // Method not present on this branch — nothing to do.
        } catch (Throwable t) {
            // Be paranoid: never let a vendor quirk crash system_server.
            android.util.Slog.d(TAG, "earlyWakeUp() not available: " + t.getMessage());
        }
    }

    /**
     * GammaOS: Opportunistically ensure the new/updated display is powered ON quickly.
     *
     * We must NOT call a non-existent LocalDisplayDevice#setDisplayState(int).
     * The correct way (per this tree) is to call requestDisplayStateLocked() and
     * run the returned Runnable (if non-null), which internally drives:
     *   - power mode via SurfaceControl
     *   - pending brightness updates
     *   - committed state bookkeeping
     */
    private static void maybePrimeDisplayOnHotplugLocked(LocalDisplayDevice device) {
        if (device == null) return;
        // If the device isn't already fully ON, try to bring it up now.
        // Access to LocalDisplayDevice members/methods is allowed (outer class).
        try {
            final int desired = android.view.Display.STATE_ON;
            if (device.mState != desired) {
                final java.lang.Runnable r = device.requestDisplayStateLocked(
                        desired,
                        // Use sentinel brightness values instead of nulls.
                        android.os.PowerManager.BRIGHTNESS_INVALID_FLOAT,
                        android.os.PowerManager.BRIGHTNESS_INVALID_FLOAT,
                        /* displayOffloadSession */ null);
                if (r != null) {
                    r.run();
                }
            }
        } catch (Throwable t) {
            android.util.Slog.d(TAG, "Prime display on hotplug skipped: " + t.getMessage());
        }
    }

    private final class LocalDisplayDevice extends DisplayDevice {
        private final long mPhysicalDisplayId;
        private final SparseArray<DisplayModeRecord> mSupportedModes = new SparseArray<>();
        private final ArrayList<Integer> mSupportedColorModes = new ArrayList<>();
        private final DisplayModeDirector.DesiredDisplayModeSpecs mDisplayModeSpecs =
                new DisplayModeDirector.DesiredDisplayModeSpecs();
        private final boolean mIsFirstDisplay;
        private final BacklightAdapter mBacklightAdapter;
        private final SidekickInternal mSidekickInternal;

        private DisplayDeviceInfo mInfo;
        private boolean mHavePendingChanges;
        private int mState = Display.STATE_UNKNOWN;
        private int mCommittedState = Display.STATE_UNKNOWN;

        // GammaOS: cache desktop-mode toggle to avoid rebuild thrash during boot.
        private boolean mLastForceDesktop;
        private final android.os.Handler mHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        // GammaOS: Fallback in case 'reported ON' for the primary is delayed.
        // If we requested STATE_ON for the primary but the framework callback lags,
        // don't starve follower displays; flush after a short grace period.
        private final Runnable mPrimaryOnTimeout = new Runnable() {
            @Override public void run() {
                synchronized (getSyncRoot()) {
                    if (!mPrimaryReportedOn) {
                        android.util.Slog.w(TAG, "Primary ON timeout; forcing follower wake");
                        mPrimaryReportedOn = true;
                        flushPendingFollowerOnLocked();
                    }
                }
            }
        };

        // This is only set in the runnable returned from requestDisplayStateLocked.
        private float mBrightnessState = PowerManager.BRIGHTNESS_INVALID_FLOAT;
        private float mSdrBrightnessState = PowerManager.BRIGHTNESS_INVALID_FLOAT;
        private float mCurrentHdrSdrRatio = Float.NaN;
        private int mDefaultModeId = INVALID_MODE_ID;
        private int mSystemPreferredModeId = INVALID_MODE_ID;
        private int mDefaultModeGroup;
        private int mUserPreferredModeId = INVALID_MODE_ID;
        // This is used only for the purpose of testing, to verify if the mode was correct when the
        // device started or booted.
        private int mActiveSfDisplayModeAtStartId = INVALID_MODE_ID;
        private Display.Mode mUserPreferredMode;
        private int mActiveModeId = INVALID_MODE_ID;
        private boolean mDisplayModeSpecsInvalid;
        private int mActiveColorMode;
        private Display.HdrCapabilities mHdrCapabilities;
        private boolean mAllmSupported;
        private boolean mGameContentTypeSupported;
        private boolean mAllmRequested;
        private boolean mGameContentTypeRequested;
        private boolean mSidekickActive;
        private SurfaceControl.StaticDisplayInfo mStaticDisplayInfo;
        // The supported display modes according to SurfaceFlinger
        private SurfaceControl.DisplayMode[] mSfDisplayModes;
        // The active display mode in SurfaceFlinger
        private SurfaceControl.DisplayMode mActiveSfDisplayMode;
        // The active display vsync period in SurfaceFlinger
        private float mActiveRenderFrameRate;
        // The current HDCP level supported by the display, 0 indicates unset
        // values are defined in hardware/interfaces/drm/aidl/android/hardware/drm/HdcpLevel.aidl
        private int mConnectedHdcpLevel;

        private DisplayEventReceiver.FrameRateOverride[] mFrameRateOverrides =
                new DisplayEventReceiver.FrameRateOverride[0];
        private boolean triedSamsungHal = false;
        private ISehSysInputDev samsungSysinput = null;

        LocalDisplayDevice(IBinder displayToken, long physicalDisplayId,
                SurfaceControl.StaticDisplayInfo staticDisplayInfo,
                SurfaceControl.DynamicDisplayInfo dynamicInfo,
                SurfaceControl.DesiredDisplayModeSpecs modeSpecs, boolean isFirstDisplay) {
            super(LocalDisplayAdapter.this, displayToken, UNIQUE_ID_PREFIX + physicalDisplayId,
                    getContext());
            mPhysicalDisplayId = physicalDisplayId;
            mIsFirstDisplay = isFirstDisplay;
            updateDisplayPropertiesLocked(staticDisplayInfo, dynamicInfo, modeSpecs);
            mSidekickInternal = LocalServices.getService(SidekickInternal.class);
            mBacklightAdapter = new BacklightAdapter(displayToken, isFirstDisplay,
                    mSurfaceControlProxy);
            mActiveSfDisplayModeAtStartId = dynamicInfo.activeDisplayModeId;
            // GammaOS: initialize and observe desktop-mode toggle (boot-safe).
            mLastForceDesktop = false; registerDesktopModeObservers();
        }

        /** Robust Settings.Global read; never throws during early boot. */
        private boolean isForceDesktopEnabledSafe() {
            try {
                final var cr = getContext().getContentResolver();
                final int vPlural = android.provider.Settings.Global.getInt(
                        cr, android.provider.Settings.Global.DEVELOPMENT_FORCE_DESKTOP_MODE_ON_EXTERNAL_DISPLAYS, 1);
                // Some branches don’t define the singular constant: use the string name directly.
                final int vSingular = android.provider.Settings.Global.getInt(cr, "development_force_desktop_mode_on_external_display", 1);
                return (vPlural != 0) || (vSingular != 0);
            } catch (Throwable t) {
                // Provider not ready yet (very early boot) or other issue: treat as OFF.
                return false;
            }
        }

        /** Observe desktop-mode toggle and republish device info when it changes. */
        private void registerDesktopModeObservers() {
            try {
                final var cr = getContext().getContentResolver();
                final ContentObserver obs = new ContentObserver(mHandler) {
                    @Override
                    public void onChange(boolean selfChange, Uri uri) {
                        synchronized (getSyncRoot()) {
                            final boolean now = isForceDesktopEnabledSafe();
                            if (now != mLastForceDesktop) {
                                mLastForceDesktop = now;
                                if (mInfo != null) {
                                    if (now) {
                                        mInfo.flags |= DisplayDeviceInfo.FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;
                                    } else {
                                        mInfo.flags &= ~DisplayDeviceInfo.FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;
                                    }
                                }
                                sendDisplayDeviceEventLocked(LocalDisplayDevice.this,
                                        DISPLAY_DEVICE_EVENT_CHANGED);
                            }
                        }
                    }
                };
                cr.registerContentObserver(
                        android.provider.Settings.Global.getUriFor(
                                android.provider.Settings.Global.DEVELOPMENT_FORCE_DESKTOP_MODE_ON_EXTERNAL_DISPLAYS),
                        /*notifyForDescendants*/ false, obs);
                // Singular key may not be defined as a constant on this branch; use the literal.
                cr.registerContentObserver(
                        android.provider.Settings.Global.getUriFor(
                                "development_force_desktop_mode_on_external_display"),
                        /*notifyForDescendants*/ false, obs);
            } catch (Throwable t) {
                // Early boot: observer can register later; info will be re-evaluated on demand.
            }
        }

        @Override
        public boolean hasStableUniqueId() {
            return true;
        }

        /**
         * Returns the boot display mode of this display.
         * @hide
         */
        @Override
        public Display.Mode getActiveDisplayModeAtStartLocked() {
            return findMode(findMatchingModeIdLocked(mActiveSfDisplayModeAtStartId));
        }

        /**
         * Returns true if there is a change.
         **/
        public boolean updateDisplayPropertiesLocked(SurfaceControl.StaticDisplayInfo staticInfo,
                SurfaceControl.DynamicDisplayInfo dynamicInfo,
                SurfaceControl.DesiredDisplayModeSpecs modeSpecs) {
            boolean changed = updateDisplayModesLocked(
                    dynamicInfo.supportedDisplayModes, dynamicInfo.preferredBootDisplayMode,
                    dynamicInfo.activeDisplayModeId, dynamicInfo.renderFrameRate, modeSpecs);
            changed |= updateStaticInfo(staticInfo);
            changed |= updateColorModesLocked(dynamicInfo.supportedColorModes,
                    dynamicInfo.activeColorMode);
            changed |= updateHdrCapabilitiesLocked(dynamicInfo.hdrCapabilities);
            changed |= updateAllmSupport(dynamicInfo.autoLowLatencyModeSupported);
            changed |= updateGameContentTypeSupport(dynamicInfo.gameContentTypeSupported);

            if (changed) {
                mHavePendingChanges = true;
            }
            return changed;
        }

        public boolean updateDisplayModesLocked(
                SurfaceControl.DisplayMode[] displayModes, int preferredSfDisplayModeId,
                int activeSfDisplayModeId, float renderFrameRate,
                SurfaceControl.DesiredDisplayModeSpecs modeSpecs) {
            mSfDisplayModes = Arrays.copyOf(displayModes, displayModes.length);
            mActiveSfDisplayMode = getModeById(displayModes, activeSfDisplayModeId);
            SurfaceControl.DisplayMode preferredSfDisplayMode =
                        getModeById(displayModes, preferredSfDisplayModeId);

            // Build an updated list of all existing modes.
            ArrayList<DisplayModeRecord> records = new ArrayList<>();
            boolean modesAdded = false;
            for (int i = 0; i < displayModes.length; i++) {
                SurfaceControl.DisplayMode mode = displayModes[i];
                List<Float> alternativeRefreshRates = new ArrayList<>();
                for (int j = 0; j < displayModes.length; j++) {
                    SurfaceControl.DisplayMode other = displayModes[j];
                    boolean isAlternative = j != i && other.width == mode.width
                            && other.height == mode.height
                            && other.peakRefreshRate != mode.peakRefreshRate
                            && other.group == mode.group;
                    if (isAlternative) {
                        alternativeRefreshRates.add(displayModes[j].peakRefreshRate);
                    }
                }
                Collections.sort(alternativeRefreshRates);

                // First, check to see if we've already added a matching mode. Since not all
                // configuration options are exposed via Display.Mode, it's possible that we have
                // multiple DisplayModes that would generate the same Display.Mode.
                boolean existingMode = false;
                for (DisplayModeRecord record : records) {
                    if (record.hasMatchingMode(mode)
                            && refreshRatesEquals(alternativeRefreshRates,
                                    record.mMode.getAlternativeRefreshRates())) {
                        existingMode = true;
                        break;
                    }
                }
                if (existingMode) {
                    continue;
                }
                // If we haven't already added a mode for this configuration to the new set of
                // supported modes then check to see if we have one in the prior set of supported
                // modes to reuse.
                DisplayModeRecord record = findDisplayModeRecord(mode, alternativeRefreshRates);
                if (record == null) {
                    float[] alternativeRates = new float[alternativeRefreshRates.size()];
                    for (int j = 0; j < alternativeRates.length; j++) {
                        alternativeRates[j] = alternativeRefreshRates.get(j);
                    }
                    record = new DisplayModeRecord(mode, alternativeRates);
                    modesAdded = true;
                }
                records.add(record);
            }

            // Get the currently active mode
            DisplayModeRecord activeRecord = null;
            for (DisplayModeRecord record : records) {
                if (record.hasMatchingMode(mActiveSfDisplayMode)) {
                    activeRecord = record;
                    break;
                }
            }

            boolean preferredModeChanged = false;

            if (preferredSfDisplayModeId != INVALID_MODE_ID && preferredSfDisplayMode != null) {
                DisplayModeRecord preferredRecord = null;
                for (DisplayModeRecord record : records) {
                    if (record.hasMatchingMode(preferredSfDisplayMode)) {
                        preferredRecord = record;
                        break;
                    }
                }

                if (preferredRecord != null) {
                    int preferredModeId = preferredRecord.mMode.getModeId();
                    if (isBootDisplayModeSupported() && mSystemPreferredModeId != preferredModeId) {
                        mSystemPreferredModeId = preferredModeId;
                        preferredModeChanged = true;
                    }
                }
            }

            boolean activeModeChanged = false;

            // Check whether SurfaceFlinger or the display device changed the active mode out from
            // under us.
            if (mActiveModeId != INVALID_MODE_ID
                    && mActiveModeId != activeRecord.mMode.getModeId()) {
                Slog.d(TAG, "The active mode was changed from SurfaceFlinger or the display"
                        + " device to " + activeRecord.mMode);
                mActiveModeId = activeRecord.mMode.getModeId();
                activeModeChanged = true;
                sendTraversalRequestLocked();
            }

            boolean renderFrameRateChanged = false;

            if (mActiveRenderFrameRate > 0 &&  mActiveRenderFrameRate != renderFrameRate) {
                Slog.d(TAG, "The render frame rate was changed from SurfaceFlinger or the display"
                        + " device to " + renderFrameRate);
                mActiveRenderFrameRate = renderFrameRate;
                renderFrameRateChanged = true;
                sendTraversalRequestLocked();
            }

            // Check whether surface flinger spontaneously changed display config specs out from
            // under us. If so, schedule a traversal to reapply our display config specs.
            if (mDisplayModeSpecs.baseModeId != INVALID_MODE_ID) {
                int activeBaseMode = findMatchingModeIdLocked(modeSpecs.defaultMode);
                // If we can't map the defaultMode index to a mode, then the physical display
                // modes must have changed, and the code below for handling changes to the
                // list of available modes will take care of updating display mode specs.
                if (activeBaseMode == INVALID_MODE_ID
                        || mDisplayModeSpecs.baseModeId != activeBaseMode
                        || !mDisplayModeSpecs.primary.equals(modeSpecs.primaryRanges)
                        || !mDisplayModeSpecs.appRequest.equals(modeSpecs.appRequestRanges)) {
                    mDisplayModeSpecsInvalid = true;
                    sendTraversalRequestLocked();
                }
            }

            boolean recordsChanged = records.size() != mSupportedModes.size() || modesAdded;
            // If the records haven't changed then we're done here.
            if (!recordsChanged) {
                return activeModeChanged || preferredModeChanged || renderFrameRateChanged;
            }

            mSupportedModes.clear();
            for (DisplayModeRecord record : records) {
                mSupportedModes.put(record.mMode.getModeId(), record);
            }

            // For a new display, we need to initialize the default mode ID.
            if (mDefaultModeId == INVALID_MODE_ID) {
                mDefaultModeId = activeRecord.mMode.getModeId();
                mDefaultModeGroup = mActiveSfDisplayMode.group;
                mActiveRenderFrameRate = renderFrameRate;
            } else if (modesAdded && activeModeChanged) {
                Slog.d(TAG, "New display modes are added and the active mode has changed, "
                        + "use active mode as default mode.");
                mDefaultModeId = activeRecord.mMode.getModeId();
                mDefaultModeGroup = mActiveSfDisplayMode.group;
                mActiveRenderFrameRate = renderFrameRate;
            } else if (findSfDisplayModeIdLocked(mDefaultModeId, mDefaultModeGroup) < 0) {
                Slog.w(TAG, "Default display mode no longer available, using currently"
                        + " active mode as default.");
                mDefaultModeId = activeRecord.mMode.getModeId();
                mDefaultModeGroup = mActiveSfDisplayMode.group;
                mActiveRenderFrameRate = renderFrameRate;
            }

            // Determine whether the display mode specs' base mode is still there.
            if (mSupportedModes.indexOfKey(mDisplayModeSpecs.baseModeId) < 0) {
                if (mDisplayModeSpecs.baseModeId != INVALID_MODE_ID) {
                    Slog.w(TAG,
                            "DisplayModeSpecs base mode no longer available, using currently"
                                    + " active mode.");
                }
                mDisplayModeSpecs.baseModeId = activeRecord.mMode.getModeId();
                mDisplayModeSpecsInvalid = true;
            }

            if (mUserPreferredMode != null) {
                mUserPreferredModeId = findUserPreferredModeIdLocked(mUserPreferredMode);
            }

            // Determine whether the active mode is still there.
            if (mSupportedModes.indexOfKey(mActiveModeId) < 0) {
                if (mActiveModeId != INVALID_MODE_ID) {
                    Slog.w(TAG, "Active display mode no longer available, reverting to default"
                            + " mode.");
                }
                mActiveModeId = getPreferredModeId();
            }

            // Schedule traversals so that we apply pending changes.
            sendTraversalRequestLocked();
            return true;
        }

        @Override
        public DisplayDeviceConfig getDisplayDeviceConfig() {
            if (mDisplayDeviceConfig == null) {
                loadDisplayDeviceConfig();
            }
            return mDisplayDeviceConfig;
        }

        private int getPreferredModeId() {
            return mUserPreferredModeId != INVALID_MODE_ID
                    ? mUserPreferredModeId
                    : mDefaultModeId;
        }

        private int getLogicalDensity() {
            DensityMapping densityMapping = getDisplayDeviceConfig().getDensityMapping();
            if (densityMapping == null) {
                return (int) (mStaticDisplayInfo.density * 160 + 0.5);
            }

            return densityMapping.getDensityForResolution(mInfo.width, mInfo.height);
        }

        private void loadDisplayDeviceConfig() {
            // Load display device config
            final Context context = getOverlayContext();
            mDisplayDeviceConfig = mInjector.createDisplayDeviceConfig(context, mPhysicalDisplayId,
                    mIsFirstDisplay, getFeatureFlags());

            // Load brightness HWC quirk
            mBacklightAdapter.setForceSurfaceControl(mDisplayDeviceConfig.hasQuirk(
                    DisplayDeviceConfig.QUIRK_CAN_SET_BRIGHTNESS_VIA_HWC));
        }

        private boolean updateStaticInfo(SurfaceControl.StaticDisplayInfo info) {
            if (Objects.equals(mStaticDisplayInfo, info)) {
                return false;
            }
            mStaticDisplayInfo = info;
            return true;
        }

        private boolean updateColorModesLocked(int[] colorModes, int activeColorMode) {
            if (colorModes == null) {
                return false;
            }

            List<Integer> pendingColorModes = new ArrayList<>();
            // Build an updated list of all existing color modes.
            boolean colorModesAdded = false;
            for (int colorMode : colorModes) {
                if (!mSupportedColorModes.contains(colorMode)) {
                    colorModesAdded = true;
                }
                pendingColorModes.add(colorMode);
            }

            boolean colorModesChanged =
                    pendingColorModes.size() != mSupportedColorModes.size()
                    || colorModesAdded;

            // If the supported color modes haven't changed then we're done here.
            if (!colorModesChanged) {
                return false;
            }

            mSupportedColorModes.clear();
            mSupportedColorModes.addAll(pendingColorModes);
            Collections.sort(mSupportedColorModes);

            // Determine whether the active color mode is still there.
            if (!mSupportedColorModes.contains(mActiveColorMode)) {
                if (mActiveColorMode != Display.COLOR_MODE_DEFAULT) {
                    Slog.w(TAG, "Active color mode no longer available, reverting"
                            + " to default mode.");
                    mActiveColorMode = Display.COLOR_MODE_DEFAULT;
                } else {
                    if (!mSupportedColorModes.isEmpty()) {
                        // This should never happen.
                        Slog.e(TAG, "Default and active color mode is no longer available!"
                                + " Reverting to first available mode.");
                        mActiveColorMode = mSupportedColorModes.get(0);
                    } else {
                        // This should really never happen.
                        Slog.e(TAG, "No color modes available!");
                    }
                }
            }
            return true;
        }

        private boolean updateHdrCapabilitiesLocked(Display.HdrCapabilities newHdrCapabilities) {
            // If the HDR capabilities haven't changed, then we're done here.
            if (Objects.equals(mHdrCapabilities, newHdrCapabilities)) {
                return false;
            }
            mHdrCapabilities = newHdrCapabilities;
            return true;
        }

        private boolean updateAllmSupport(boolean supported) {
            if (mAllmSupported == supported) {
                return false;
            }
            mAllmSupported = supported;
            return true;
        }

        private boolean updateGameContentTypeSupport(boolean supported) {
            if (mGameContentTypeSupported == supported) {
                return false;
            }
            mGameContentTypeSupported = supported;
            return true;
        }

        private SurfaceControl.DisplayMode getModeById(SurfaceControl.DisplayMode[] supportedModes,
                int modeId) {
            for (SurfaceControl.DisplayMode mode : supportedModes) {
                if (mode.id == modeId) {
                    return mode;
                }
            }
            Slog.e(TAG, "Can't find display mode with id " + modeId);
            return null;
        }

        private DisplayModeRecord findDisplayModeRecord(SurfaceControl.DisplayMode mode,
                List<Float> alternativeRefreshRates) {
            for (int i = 0; i < mSupportedModes.size(); i++) {
                DisplayModeRecord record = mSupportedModes.valueAt(i);
                if (record.hasMatchingMode(mode)
                        && refreshRatesEquals(alternativeRefreshRates,
                                record.mMode.getAlternativeRefreshRates())
                        && hdrTypesEqual(mode.supportedHdrTypes,
                            record.mMode.getSupportedHdrTypes())) {
                    return record;
                }
            }
            return null;
        }

        private boolean refreshRatesEquals(List<Float> list, float[] array) {
            if (list.size() != array.length) {
                return false;
            }
            for (int i = 0; i < list.size(); i++) {
                if (Float.floatToIntBits(list.get(i)) != Float.floatToIntBits(array[i])) {
                    return false;
                }
            }
            return true;
        }

        @Override
        public void applyPendingDisplayDeviceInfoChangesLocked() {
            if (mHavePendingChanges) {
                mInfo = null;
                mHavePendingChanges = false;
            }
        }

        @Override
        public DisplayDeviceInfo getDisplayDeviceInfoLocked() {
            final boolean forceDesktop = isForceDesktopEnabledSafe();
            if (mInfo == null) {
                final boolean isSecondary = !mIsFirstDisplay;
                mInfo = new DisplayDeviceInfo();
                mInfo.width = mActiveSfDisplayMode.width;
                mInfo.height = mActiveSfDisplayMode.height;
                mInfo.modeId = mActiveModeId;
                mInfo.renderFrameRate = mActiveRenderFrameRate;
                mInfo.defaultModeId = getPreferredModeId();
                mInfo.userPreferredModeId = mUserPreferredModeId;
                mInfo.supportedModes = getDisplayModes(mSupportedModes);
                mInfo.colorMode = mActiveColorMode;
                mInfo.allmSupported = mAllmSupported;
                mInfo.gameContentTypeSupported = mGameContentTypeSupported;
                mInfo.supportedColorModes =
                        new int[mSupportedColorModes.size()];
                for (int i = 0; i < mSupportedColorModes.size(); i++) {
                    mInfo.supportedColorModes[i] = mSupportedColorModes.get(i);
                }
                mInfo.hdrCapabilities = mHdrCapabilities;
                mInfo.appVsyncOffsetNanos = mActiveSfDisplayMode.appVsyncOffsetNanos;
                mInfo.presentationDeadlineNanos = mActiveSfDisplayMode.presentationDeadlineNanos;
                mInfo.state = mState;
                mInfo.committedState = mCommittedState;
                mInfo.uniqueId = getUniqueId();
                final DisplayAddress.Physical physicalAddress =
                        DisplayAddress.fromPhysicalDisplayId(mPhysicalDisplayId);
                mInfo.address = physicalAddress;
                mInfo.densityDpi = getLogicalDensity();
                mInfo.xDpi = mActiveSfDisplayMode.xDpi;
                mInfo.yDpi = mActiveSfDisplayMode.yDpi;
                mInfo.deviceProductInfo = mStaticDisplayInfo.deviceProductInfo;

                if (mConnectedHdcpLevel != 0) {
                    mStaticDisplayInfo.secure = mConnectedHdcpLevel >= MediaDrm.HDCP_V1;
                }
                // GammaOS: Only coerce UNKNOWN->ON on secondary if explicitly opted-in.
                // We don't want sleep to be undone by forcing ON during power transitions.
                if (isSecondary &&
                        android.os.SystemProperties.getBoolean(
                                "persist.gammaos.sec_force_on", /*def*/ false)) {
                    if (mState == Display.STATE_UNKNOWN) mState = Display.STATE_ON;
                    if (mCommittedState == Display.STATE_UNKNOWN) mCommittedState = Display.STATE_ON;
                }
                if (mStaticDisplayInfo.secure) {
                    mInfo.flags = DisplayDeviceInfo.FLAG_SECURE
                            | DisplayDeviceInfo.FLAG_SUPPORTS_PROTECTED_BUFFERS;
                }

                final Resources res = getOverlayContext().getResources();

                mInfo.flags |= DisplayDeviceInfo.FLAG_ALLOWED_TO_BE_DEFAULT_DISPLAY;

                if (mIsFirstDisplay) {
                    if (res.getBoolean(R.bool.config_mainBuiltInDisplayIsRound)
                            || (Build.IS_EMULATOR
                            && SystemProperties.getBoolean(PROPERTY_EMULATOR_CIRCULAR, false))) {
                        mInfo.flags |= DisplayDeviceInfo.FLAG_ROUND;
                    }
                } else {
                    if (!res.getBoolean(R.bool.config_localDisplaysMirrorContent)) {
                        mInfo.flags |= DisplayDeviceInfo.FLAG_OWN_CONTENT_ONLY;
                    }

                    if (isDisplayPrivate(physicalAddress)) {
                        mInfo.flags |= DisplayDeviceInfo.FLAG_PRIVATE;
                    }
                }

                if (DisplayCutout.getMaskBuiltInDisplayCutout(res, mInfo.uniqueId)) {
                    mInfo.flags |= DisplayDeviceInfo.FLAG_MASK_DISPLAY_CUTOUT;
                }

                final Display.Mode maxDisplayMode =
                        DisplayUtils.getMaximumResolutionDisplayMode(mInfo.supportedModes);
                final int maxWidth =
                        maxDisplayMode == null ? mInfo.width : maxDisplayMode.getPhysicalWidth();
                final int maxHeight =
                        maxDisplayMode == null ? mInfo.height : maxDisplayMode.getPhysicalHeight();

                // We cannot determine cutouts and rounded corners of external displays.
                if (mStaticDisplayInfo.isInternal) {
                    mInfo.displayCutout = DisplayCutout.fromResourcesRectApproximation(res,
                            mInfo.uniqueId, maxWidth, maxHeight, mInfo.width, mInfo.height);
                    mInfo.roundedCorners = RoundedCorners.fromResources(
                            res, mInfo.uniqueId, maxWidth, maxHeight, mInfo.width, mInfo.height);
                }

                mInfo.installOrientation = mStaticDisplayInfo.installOrientation;

                mInfo.displayShape = DisplayShape.fromResources(
                        res, mInfo.uniqueId, maxWidth, maxHeight, mInfo.width, mInfo.height);

                mInfo.name = getDisplayDeviceConfig().getName();

                if (mStaticDisplayInfo.isInternal) {
                    mInfo.type = Display.TYPE_INTERNAL;
                    mInfo.touch = DisplayDeviceInfo.TOUCH_INTERNAL;
                    mInfo.flags |= DisplayDeviceInfo.FLAG_ROTATES_WITH_CONTENT;
                    if (mInfo.name == null) {
                        mInfo.name = res.getString(R.string.display_manager_built_in_display_name);
                    }
                } else {
                    mInfo.type = Display.TYPE_EXTERNAL;
                    mInfo.touch = DisplayDeviceInfo.TOUCH_EXTERNAL;
                    mInfo.flags |= DisplayDeviceInfo.FLAG_PRESENTATION;
                    if (mInfo.name == null) {
                        mInfo.name = getContext().getResources().getString(
                                R.string.display_manager_hdmi_display_name);
                    }
                }
                // GammaOS: ensure unique names for multiple internal displays so apps that
                // compare Display.getName() can distinguish them. Enabled by default.
                if (SystemProperties.getBoolean("persist.gammaos.display.unique_names", true)
                        && mInfo.type == Display.TYPE_INTERNAL) {
                    final int port = physicalAddress != null ? physicalAddress.getPort() : -1;
                    mInfo.name = mInfo.name + " (port " + port + ")";
                }
                mInfo.frameRateOverrides = mFrameRateOverrides;

                // The display is trusted since it is created by system.
                mInfo.flags |= DisplayDeviceInfo.FLAG_TRUSTED;
                // GammaOS: Secondary fixed panel is its own group AND presentation-capable
                // even if it's an INTERNAL local display (stock behaviour on dual-screen devices).
                if (isSecondary) {
                    mInfo.flags |= DisplayDeviceInfo.FLAG_OWN_DISPLAY_GROUP;
                    mInfo.flags |= DisplayDeviceInfo.FLAG_PRESENTATION;
                    // Also show system decor when dev toggle demands it (keeps previous behavior)
                    if (forceDesktop) {
                        mInfo.flags |= DisplayDeviceInfo.FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;
                    }
                }
                mInfo.brightnessMinimum = PowerManager.BRIGHTNESS_MIN;
                mInfo.brightnessMaximum = PowerManager.BRIGHTNESS_MAX;
                mInfo.brightnessDefault = getDisplayDeviceConfig().getBrightnessDefault();
                mInfo.hdrSdrRatio = mCurrentHdrSdrRatio;
                // GammaOS: when dev toggle is ON, expose system decor (navbar/status bar).
                if (forceDesktop) {
                    mInfo.flags |= DisplayDeviceInfo.FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;
                }
                mLastForceDesktop = forceDesktop;
            } else if (mLastForceDesktop != forceDesktop) {
                // Rebuild with new flag state and publish change.
                if (mInfo != null) {
                    if (forceDesktop) {
                        mInfo.flags |= DisplayDeviceInfo.FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;
                    } else {
                        mInfo.flags &= ~DisplayDeviceInfo.FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS;
                    }
                }
                mLastForceDesktop = forceDesktop;
                return mInfo;
            }
            return mInfo;
        }

        @Override
        public Runnable requestDisplayStateLocked(
                final int state,
                final float brightnessState,
                final float sdrBrightnessState,
                @Nullable DisplayOffloadSessionImpl displayOffloadSession) {

            // Assume that the brightness is off if the display is being turned off.
            assert state != Display.STATE_OFF
                    || brightnessState == PowerManager.BRIGHTNESS_OFF_FLOAT;
            final boolean stateChanged = (mState != state);
            final boolean brightnessChanged = mBrightnessState != brightnessState
                    || mSdrBrightnessState != sdrBrightnessState;
            if (stateChanged || brightnessChanged) {
                final long physicalDisplayId = mPhysicalDisplayId;
                final IBinder token = getDisplayTokenLocked();
                final int oldState = mState;

                if (stateChanged) {
                    mState = state;
                    updateDeviceInfoLocked();
                }

                // Defer actually setting the display state until after we have exited
                // the critical section since it can take hundreds of milliseconds
                // to complete.
                return new Runnable() {
                    @Override
                    public void run() {
                        // GammaOS: If we're bringing the primary up, arm a short timeout so
                        // followers won't stall waiting for the "reported ON" callback.
                        if (isGammaTweaksEnabled() && mIsFirstDisplay && state == Display.STATE_ON) {
                            mHandler.removeCallbacks(mPrimaryOnTimeout);
                            // 400ms is usually enough for SF/HWC to report ON under load.
                            mHandler.postDelayed(mPrimaryOnTimeout, 400);
                        }
                        // Exit a suspended state before making any changes.
                        int currentState = oldState;
                        if (Display.isSuspendedState(oldState)
                                || oldState == Display.STATE_UNKNOWN) {
                            if (!Display.isSuspendedState(state)) {
                                setDisplayState(state);
                                currentState = state;
                            } else if (state == Display.STATE_DOZE_SUSPEND
                                    || oldState == Display.STATE_DOZE_SUSPEND) {
                                setDisplayState(Display.STATE_DOZE);
                                currentState = Display.STATE_DOZE;
                            } else if (state == Display.STATE_ON_SUSPEND
                                    || oldState == Display.STATE_ON_SUSPEND) {
                                setDisplayState(Display.STATE_ON);
                                currentState = Display.STATE_ON;

                            // If UNKNOWN, we still want to set the initial display state,
                            // otherwise, return early.
                            } else if (oldState != Display.STATE_UNKNOWN) {
                                return; // old state and new state is off
                            }
                        }

                        // Apply brightness changes given that we are in a non-suspended state.
                        if (brightnessChanged) {
                            setDisplayBrightness(brightnessState, sdrBrightnessState);
                            mBrightnessState = brightnessState;
                            mSdrBrightnessState = sdrBrightnessState;
                        }

                        // Enter the final desired state, possibly suspended.
                        if (state != currentState) {
                            setDisplayState(state);
                        }
                    }

                    private void setDisplayState(int state) {
                        if (DEBUG) {
                            Slog.d(TAG, "setDisplayState("
                                    + "id=" + physicalDisplayId
                                    + ", state=" + Display.stateToString(state) + ")");
                        }
 
                        // GammaOS: Defer follower ON until the primary display has reported ON.
                        if (isGammaTweaksEnabled() && state == Display.STATE_ON && !mIsFirstDisplay) {
                            boolean shouldDefer = false;
                            synchronized (getSyncRoot()) {
                                shouldDefer = !LocalDisplayAdapter.this.mPrimaryReportedOn;
                                if (shouldDefer) {
                                    if (DEBUG) Slog.d(TAG, "Deferring follower display ON until primary is ready");
                                    LocalDisplayAdapter.this.mPendingFollowerOn.add(LocalDisplayDevice.this);
                                }
                            }
                            if (shouldDefer) return;
                        }

                        boolean isDisplayOffloadEnabled =
                                getFeatureFlags().isDisplayOffloadEnabled();

                        // We must tell sidekick/displayoffload to stop controlling the display
                        // before we can change its power mode, so do that first.
                        if (isDisplayOffloadEnabled) {
                            if (displayOffloadSession != null
                                    && !DisplayOffloadSession.isSupportedOffloadState(state)) {
                                displayOffloadSession.stopOffload();
                            }
                        } else {
                            if (mSidekickActive) {
                                Trace.traceBegin(Trace.TRACE_TAG_POWER,
                                        "SidekickInternal#endDisplayControl");
                                try {
                                    mSidekickInternal.endDisplayControl();
                                } finally {
                                    Trace.traceEnd(Trace.TRACE_TAG_POWER);
                                }
                                mSidekickActive = false;
                            }
                        }

                        if (!triedSamsungHal) {
                            triedSamsungHal = true;
                            try {
                                samsungSysinput = ISehSysInputDev.getService();
                            } catch(Throwable t) {}
                        }
                        final int mode = getPowerModeForState(state);
                        Trace.traceBegin(Trace.TRACE_TAG_POWER, "setDisplayState("
                                + "id=" + physicalDisplayId
                                + ", state=" + Display.stateToString(state) + ")");
 
                        // GammaOS: Wake SF pipelines a touch early on primary; use reflection-safe helper.
                        if (isGammaTweaksEnabled() && mIsFirstDisplay) {
                            maybeEarlyWakeUpSurfaceFlinger();
                        }

                        if (samsungSysinput != null) {
                            try {
                                Log.d("PHH", "setTspEnable 1, " + state + ", true");
                                samsungSysinput.setTspEnable(1, state, true);
                            } catch(Throwable t) {
                                Log.d("PHH", "Failed settings tsp enable", t);
                            }
                        }

                        try {
                            // GammaOS split brightness: allow true backlight OFF only when the
                            // display considered "off" by policy/state, not via user slider.
                            mBacklightAdapter.onPowerStateChanged(state);
                            mSurfaceControlProxy.setDisplayPowerMode(token, mode);
                            Trace.traceCounter(Trace.TRACE_TAG_POWER, "DisplayPowerMode", mode);
                            // GammaOS: If we just turned the primary ON, mark it and resume followers.
                            if (isGammaTweaksEnabled() && mIsFirstDisplay) {
                                synchronized (getSyncRoot()) {
                                    // Cancel timeout as soon as the real 'reported ON' arrives.
                                    mHandler.removeCallbacks(mPrimaryOnTimeout);
                                    if (state == Display.STATE_ON) {
                                        LocalDisplayAdapter.this.mPrimaryReportedOn = true;
                                        if (!LocalDisplayAdapter.this.mPendingFollowerOn.isEmpty()) {
                                            if (DEBUG) Slog.d(TAG, "Resuming deferred follower display ON");
                                            flushPendingFollowerOnLocked();
                                        }
                                    } else if (mode == SurfaceControl.POWER_MODE_OFF) {
                                        // Primary is going OFF; clear the ready flag for the next wake.
                                        LocalDisplayAdapter.this.mPrimaryReportedOn = false;
                                        // Also cancel any pending timeout when going OFF.
                                        mHandler.removeCallbacks(mPrimaryOnTimeout);
                                        
                                    }
                                }
                            }
                        } finally {
                            Trace.traceEnd(Trace.TRACE_TAG_POWER);
                        }

                        if (samsungSysinput != null) {
                            try {
                                Log.d("PHH", "setTspEnable 1, " + state + ", false");
                                samsungSysinput.setTspEnable(1, state, false);
                            } catch(Throwable t) {
                                Log.d("PHH", "Failed settings tsp enable", t);
                            }
                        }

                        setCommittedState(state);

                        // If we're entering a suspended (but not OFF) power state and we
                        // have a sidekick/displayoffload available, tell it now that it can take
                        // control.
                        if (isDisplayOffloadEnabled) {
                            if (displayOffloadSession != null
                                    && DisplayOffloadSession.isSupportedOffloadState(state)) {
                                displayOffloadSession.startOffload();
                            }
                        } else {
                            if (Display.isSuspendedState(state) && state != Display.STATE_OFF
                                    && mSidekickInternal != null && !mSidekickActive) {
                                Trace.traceBegin(Trace.TRACE_TAG_POWER,
                                        "SidekickInternal#startDisplayControl");
                                try {
                                    mSidekickActive = mSidekickInternal.startDisplayControl(state);
                                } finally {
                                    Trace.traceEnd(Trace.TRACE_TAG_POWER);
                                }
                            }
                        }
                    }

                    private void setCommittedState(int state) {
                        // After the display state is set, let's update the committed state.
                        synchronized (getSyncRoot()) {
                            mCommittedState = state;
                            updateDeviceInfoLocked();
                        }
                    }


                    private void setDisplayBrightness(float brightnessState,
                            float sdrBrightnessState) {
                        // brightnessState includes invalid, off and full range.
                        if (Float.isNaN(brightnessState) || Float.isNaN(sdrBrightnessState)) {
                            return;
                        }

                        if (DEBUG) {
                            Slog.d(TAG, "setDisplayBrightness("
                                    + "id=" + physicalDisplayId
                                    + ", brightnessState=" + brightnessState
                                    + ", sdrBrightnessState=" + sdrBrightnessState + ")");
                        }

                        Trace.traceBegin(Trace.TRACE_TAG_POWER, "setDisplayBrightness("
                                + "id=" + physicalDisplayId + ", brightnessState="
                                + brightnessState + ", sdrBrightnessState=" + sdrBrightnessState
                                + ")");
                        try {
                            final float backlight = brightnessToBacklight(brightnessState);
                            final float sdrBacklight = brightnessToBacklight(sdrBrightnessState);

                            final float nits = backlightToNits(backlight);
                            final float sdrNits = backlightToNits(sdrBacklight);

                            mBacklightAdapter.setBacklight(sdrBacklight, sdrNits, backlight, nits);
                            Trace.traceCounter(Trace.TRACE_TAG_POWER,
                                    "ScreenBrightness",
                                    BrightnessSynchronizer.brightnessFloatToInt(brightnessState));
                            Trace.traceCounter(Trace.TRACE_TAG_POWER,
                                    "SdrScreenBrightness",
                                    BrightnessSynchronizer.brightnessFloatToInt(
                                            sdrBrightnessState));

                            if (getDisplayDeviceConfig().hasSdrToHdrRatioSpline()) {
                                handleHdrSdrNitsChanged(nits, sdrNits);
                            }

                        } finally {
                            Trace.traceEnd(Trace.TRACE_TAG_POWER);
                        }
                    }

                    private float brightnessToBacklight(float brightness) {
                        if (brightness == PowerManager.BRIGHTNESS_OFF_FLOAT) {
                            return PowerManager.BRIGHTNESS_OFF_FLOAT;
                        } else {
                            return getDisplayDeviceConfig().getBacklightFromBrightness(brightness);
                        }
                    }

                    private float backlightToNits(float backlight) {
                        return getDisplayDeviceConfig().getNitsFromBacklight(backlight);
                    }

                    void handleHdrSdrNitsChanged(float displayNits, float sdrNits) {
                        final float newHdrSdrRatio;
                        if (displayNits != INVALID_NITS && sdrNits != INVALID_NITS) {
                            // Ensure the ratio stays >= 1.0f as values below that are nonsensical
                            newHdrSdrRatio = Math.max(1.f, displayNits / sdrNits);
                        } else {
                            newHdrSdrRatio = Float.NaN;
                        }
                        if (!BrightnessSynchronizer.floatEquals(
                                mCurrentHdrSdrRatio, newHdrSdrRatio)) {
                            synchronized (getSyncRoot()) {
                                mCurrentHdrSdrRatio = newHdrSdrRatio;
                                updateDeviceInfoLocked();
                            }
                        }
                    }
                };
            }
            return null;
        }

        @Override
        public void setUserPreferredDisplayModeLocked(Display.Mode mode) {
            final int oldModeId = getPreferredModeId();
            mUserPreferredMode = mode;
            // When clearing the user preferred mode we need to also reset the default mode. This is
            // used by DisplayModeDirector to determine the default resolution, so if we don't clear
            // it then the resolution won't reset to what it would've been prior to setting a user
            // preferred display mode.
            if (mode == null && mSystemPreferredModeId != INVALID_MODE_ID) {
                mDefaultModeId = mSystemPreferredModeId;
            }
            if (mode != null && (mode.isRefreshRateSet() || mode.isResolutionSet())) {
                Display.Mode matchingSupportedMode;
                matchingSupportedMode = findMode(mode.getPhysicalWidth(),
                        mode.getPhysicalHeight(), mode.getRefreshRate());
                if (matchingSupportedMode != null) {
                    mUserPreferredMode = matchingSupportedMode;
                }
            }

            mUserPreferredModeId = findUserPreferredModeIdLocked(mUserPreferredMode);

            if (oldModeId == getPreferredModeId()) {
                return;
            }
            updateDeviceInfoLocked();

            if (!isBootDisplayModeSupported()) {
                return;
            }
            if (mUserPreferredModeId == INVALID_MODE_ID) {
                mSurfaceControlProxy.clearBootDisplayMode(getDisplayTokenLocked());
            } else {
                int preferredSfDisplayModeId = findSfDisplayModeIdLocked(
                        mUserPreferredMode.getModeId(), mDefaultModeGroup);
                mSurfaceControlProxy.setBootDisplayMode(getDisplayTokenLocked(),
                        preferredSfDisplayModeId);
            }
        }

        @Override
        public Display.Mode getUserPreferredDisplayModeLocked() {
            return mUserPreferredMode;
        }

        @Override
        public Display.Mode getSystemPreferredDisplayModeLocked() {
            return findMode(mSystemPreferredModeId);
        }

        @Override
        public void setRequestedColorModeLocked(int colorMode) {
            requestColorModeLocked(colorMode);
        }

        @Override
        public void setDesiredDisplayModeSpecsLocked(
                DisplayModeDirector.DesiredDisplayModeSpecs displayModeSpecs) {
            if (displayModeSpecs.baseModeId == 0) {
                // Bail if the caller is requesting a null mode. We'll get called again shortly with
                // a valid mode.
                return;
            }

            // Find the mode Id based on the desired mode specs. In case there is more than one
            // mode matching the mode spec, prefer the one that is in the default mode group.
            // For now the default config mode is taken from the active mode when we got the
            // hotplug event for the display. In the future we might want to change the default
            // mode based on vendor requirements.
            // Note: We prefer the default mode group over the current one as this is the mode
            // group the vendor prefers.
            int baseSfModeId = findSfDisplayModeIdLocked(displayModeSpecs.baseModeId,
                    mDefaultModeGroup);
            if (baseSfModeId < 0) {
                // When a display is hotplugged, it's possible for a mode to be removed that was
                // previously valid. Because of the way display changes are propagated through the
                // framework, and the caching of the display mode specs in LogicalDisplay, it's
                // possible we'll get called with a stale mode id that no longer represents a valid
                // mode. This should only happen in extremely rare cases. A followup call will
                // contain a valid mode id.
                Slog.w(TAG,
                        "Ignoring request for invalid base mode id " + displayModeSpecs.baseModeId);
                updateDeviceInfoLocked();
                return;
            }
            if (mDisplayModeSpecsInvalid || !displayModeSpecs.equals(mDisplayModeSpecs)) {
                mDisplayModeSpecsInvalid = false;
                mDisplayModeSpecs.copyFrom(displayModeSpecs);
                getHandler().sendMessage(PooledLambda.obtainMessage(
                        LocalDisplayDevice::setDesiredDisplayModeSpecsAsync, this,
                        getDisplayTokenLocked(),
                        new SurfaceControl.DesiredDisplayModeSpecs(baseSfModeId,
                                mDisplayModeSpecs.allowGroupSwitching,
                                mDisplayModeSpecs.primary,
                                mDisplayModeSpecs.appRequest)));
            }
        }

        private void setDesiredDisplayModeSpecsAsync(IBinder displayToken,
                SurfaceControl.DesiredDisplayModeSpecs modeSpecs) {
            // Do not lock when calling these SurfaceControl methods because they are sync
            // operations that may block for a while when setting display power mode.
            mSurfaceControlProxy.setDesiredDisplayModeSpecs(displayToken, modeSpecs);
        }

        @Override
        public void onOverlayChangedLocked() {
            updateDeviceInfoLocked();
        }

        public void onActiveDisplayModeChangedLocked(int sfModeId, float renderFrameRate) {
            if (updateActiveModeLocked(sfModeId, renderFrameRate)) {
                updateDeviceInfoLocked();
            }
        }

        public void onFrameRateOverridesChanged(
                DisplayEventReceiver.FrameRateOverride[] overrides) {
            if (updateFrameRateOverridesLocked(overrides)) {
                updateDeviceInfoLocked();
            }
        }

        public void onHdcpLevelsChangedLocked(int connectedLevel, int maxLevel) {
            if (updateHdcpLevelsLocked(connectedLevel, maxLevel)) {
                updateDeviceInfoLocked();
            }
        }

        public boolean updateActiveModeLocked(int activeSfModeId, float renderFrameRate) {
            if (mActiveSfDisplayMode.id == activeSfModeId
                    && mActiveRenderFrameRate == renderFrameRate) {
                return false;
            }
            mActiveSfDisplayMode = getModeById(mSfDisplayModes, activeSfModeId);
            mActiveModeId = findMatchingModeIdLocked(activeSfModeId);
            if (mActiveModeId == INVALID_MODE_ID) {
                Slog.w(TAG, "In unknown mode after setting allowed modes"
                        + ", activeModeId=" + activeSfModeId);
            }
            mActiveRenderFrameRate = renderFrameRate;
            return true;
        }

        public boolean updateFrameRateOverridesLocked(
                DisplayEventReceiver.FrameRateOverride[] overrides) {
            if (Arrays.equals(overrides, mFrameRateOverrides)) {
                return false;
            }

            mFrameRateOverrides = overrides;
            return true;
        }

        public boolean updateHdcpLevelsLocked(int connectedLevel, int maxLevel) {
            if (connectedLevel > maxLevel) {
                Slog.w(TAG, "HDCP connected level: " + connectedLevel
                        + " is larger than max level: " + maxLevel
                        + ", ignoring request.");
                return false;
            }

            if (mConnectedHdcpLevel == connectedLevel) {
                return false;
            }

            mConnectedHdcpLevel = connectedLevel;
            return true;
        }

        public void requestColorModeLocked(int colorMode) {
            if (mActiveColorMode == colorMode) {
                return;
            }
            if (!mSupportedColorModes.contains(colorMode)) {
                Slog.w(TAG, "Unable to find color mode " + colorMode
                        + ", ignoring request.");
                return;
            }

            mActiveColorMode = colorMode;
            getHandler().sendMessage(PooledLambda.obtainMessage(
                    LocalDisplayDevice::requestColorModeAsync, this,
                    getDisplayTokenLocked(), colorMode));
        }

        private void requestColorModeAsync(IBinder displayToken, int colorMode) {
            // Do not lock when calling this SurfaceControl method because it is a sync operation
            // that may block for a while when setting display power mode.
            mSurfaceControlProxy.setActiveColorMode(displayToken, colorMode);
            synchronized (getSyncRoot()) {
                updateDeviceInfoLocked();
            }
        }

        @Override
        public void setAutoLowLatencyModeLocked(boolean on) {
            if (mAllmRequested == on) {
                return;
            }

            mAllmRequested = on;

            if (!mAllmSupported) {
                Slog.d(TAG, "Unable to set ALLM because the connected display "
                        + "does not support ALLM.");
                return;
            }

            mSurfaceControlProxy.setAutoLowLatencyMode(getDisplayTokenLocked(), on);
        }

        @Override
        public void setGameContentTypeLocked(boolean on) {
            if (mGameContentTypeRequested == on) {
                return;
            }

            mGameContentTypeRequested = on;

            // Even if game content type is not supported on the connected display we
            // propagate the requested state down to the HAL. This is because some devices
            // with external displays, such as Android TV set-top boxes, use this signal
            // to disable/enable on-device processing.
            // TODO(b/202378408) set game content type only if it's supported once we have a
            // separate API for disabling on-device processing.
            mSurfaceControlProxy.setGameContentType(getDisplayTokenLocked(), on);
        }

        @Override
        public void dumpLocked(PrintWriter pw) {
            super.dumpLocked(pw);
            pw.println("mPhysicalDisplayId=" + mPhysicalDisplayId);
            pw.println("mDisplayModeSpecs={" + mDisplayModeSpecs + "}");
            pw.println("mDisplayModeSpecsInvalid=" + mDisplayModeSpecsInvalid);
            pw.println("mActiveModeId=" + mActiveModeId);
            pw.println("mActiveColorMode=" + mActiveColorMode);
            pw.println("mDefaultModeId=" + mDefaultModeId);
            pw.println("mUserPreferredModeId=" + mUserPreferredModeId);
            pw.println("mState=" + Display.stateToString(mState));
            pw.println("mCommittedState=" + Display.stateToString(mCommittedState));
            pw.println("mBrightnessState=" + mBrightnessState);
            pw.println("mBacklightAdapter=" + mBacklightAdapter);
            pw.println("mAllmSupported=" + mAllmSupported);
            pw.println("mAllmRequested=" + mAllmRequested);
            pw.println("mGameContentTypeSupported=" + mGameContentTypeSupported);
            pw.println("mGameContentTypeRequested=" + mGameContentTypeRequested);
            pw.println("mStaticDisplayInfo=" + mStaticDisplayInfo);
            pw.println("mSfDisplayModes=");
            for (SurfaceControl.DisplayMode sfDisplayMode : mSfDisplayModes) {
                pw.println("  " + sfDisplayMode);
            }
            pw.println("mActiveSfDisplayMode=" + mActiveSfDisplayMode);
            pw.println("mActiveRenderFrameRate=" + mActiveRenderFrameRate);
            pw.println("mSupportedModes=");
            for (int i = 0; i < mSupportedModes.size(); i++) {
                pw.println("  " + mSupportedModes.valueAt(i));
            }
            pw.println("mSupportedColorModes=" + mSupportedColorModes);
            pw.println("mDisplayDeviceConfig=" + mDisplayDeviceConfig);
        }

        private int findSfDisplayModeIdLocked(int displayModeId, int modeGroup) {
            int matchingSfDisplayModeId = INVALID_MODE_ID;
            DisplayModeRecord record = mSupportedModes.get(displayModeId);
            if (record != null) {
                for (SurfaceControl.DisplayMode mode : mSfDisplayModes) {
                    if (record.hasMatchingMode(mode)) {
                        if (matchingSfDisplayModeId == INVALID_MODE_ID) {
                            matchingSfDisplayModeId = mode.id;
                        }

                        // Prefer to return a mode that matches the modeGroup
                        if (mode.group == modeGroup) {
                            return mode.id;
                        }
                    }
                }
            }
            return matchingSfDisplayModeId;
        }

        // Returns a mode with id = modeId.
        private Display.Mode findMode(int modeId) {
            for (int i = 0; i < mSupportedModes.size(); i++) {
                Display.Mode supportedMode = mSupportedModes.valueAt(i).mMode;
                if (supportedMode.getModeId() == modeId) {
                    return supportedMode;
                }
            }
            return null;
        }

       // Returns a mode with resolution (width, height) and/or refreshRate. If any one of the
       // resolution or refresh-rate is valid, a mode having the valid parameters is returned.
        private Display.Mode findMode(int width, int height, float refreshRate) {
            for (int i = 0; i < mSupportedModes.size(); i++) {
                Display.Mode supportedMode = mSupportedModes.valueAt(i).mMode;
                if (supportedMode.matchesIfValid(width, height, refreshRate)) {
                    return supportedMode;
                }
            }
            return null;
        }

        private int findUserPreferredModeIdLocked(Display.Mode userPreferredMode) {
            if (userPreferredMode != null) {
                for (int i = 0; i < mSupportedModes.size(); i++) {
                    Display.Mode supportedMode = mSupportedModes.valueAt(i).mMode;
                    if (userPreferredMode.matches(supportedMode.getPhysicalWidth(),
                            supportedMode.getPhysicalHeight(),
                            supportedMode.getRefreshRate())) {
                        return supportedMode.getModeId();
                    }
                }
            }
            return INVALID_MODE_ID;
        }

        private int findMatchingModeIdLocked(int sfModeId) {
            SurfaceControl.DisplayMode mode = getModeById(mSfDisplayModes, sfModeId);
            if (mode == null) {
                Slog.e(TAG, "Invalid display mode ID " + sfModeId);
                return INVALID_MODE_ID;
            }
            for (int i = 0; i < mSupportedModes.size(); i++) {
                DisplayModeRecord record = mSupportedModes.valueAt(i);
                if (record.hasMatchingMode(mode)) {
                    return record.mMode.getModeId();
                }
            }
            return INVALID_MODE_ID;
        }

        private void updateDeviceInfoLocked() {
            mInfo = null;
            sendDisplayDeviceEventLocked(this, DISPLAY_DEVICE_EVENT_CHANGED);
        }

        private Display.Mode[] getDisplayModes(SparseArray<DisplayModeRecord> records) {
            final int size = records.size();
            Display.Mode[] modes = new Display.Mode[size];
            for (int i = 0; i < size; i++) {
                DisplayModeRecord record = records.valueAt(i);
                modes[i] = record.mMode;
            }
            return modes;
        }

        private boolean isDisplayPrivate(DisplayAddress.Physical physicalAddress) {
            if (physicalAddress == null) {
                return false;
            }
            final Resources res = getOverlayContext().getResources();
            int[] ports = res.getIntArray(R.array.config_localPrivateDisplayPorts);
            if (ports != null) {
                int port = physicalAddress.getPort();
                for (int p : ports) {
                    if (p == port) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private boolean hdrTypesEqual(int[] modeHdrTypes, int[] recordHdrTypes) {
        int[] modeHdrTypesCopy = Arrays.copyOf(modeHdrTypes, modeHdrTypes.length);
        Arrays.sort(modeHdrTypesCopy);
        // Record HDR types are already sorted when we create the DisplayModeRecord
        return Arrays.equals(modeHdrTypesCopy, recordHdrTypes);
    }

    /** Supplies a context whose Resources apply runtime-overlays */
    Context getOverlayContext() {
        if (mOverlayContext == null) {
            mOverlayContext = ActivityThread.currentActivityThread().getSystemUiContext();
        }
        return mOverlayContext;
    }

    /**
     * Keeps track of a display mode.
     */
    private static final class DisplayModeRecord {
        public final Display.Mode mMode;

        DisplayModeRecord(SurfaceControl.DisplayMode mode,
                float[] alternativeRefreshRates) {
            mMode = createMode(mode.width, mode.height, mode.peakRefreshRate, mode.vsyncRate,
                    alternativeRefreshRates, mode.supportedHdrTypes);
        }

        /**
         * Returns whether the mode generated by the given DisplayModes matches the mode
         * contained by the record modulo mode ID.
         *
         * Note that this doesn't necessarily mean that the DisplayModes are identical, just
         * that they generate identical modes.
         */
        public boolean hasMatchingMode(SurfaceControl.DisplayMode mode) {
            return mMode.getPhysicalWidth() == mode.width
                    && mMode.getPhysicalHeight() == mode.height
                    && Float.floatToIntBits(mMode.getRefreshRate())
                            == Float.floatToIntBits(mode.peakRefreshRate)
                    && Float.floatToIntBits(mMode.getVsyncRate())
                            == Float.floatToIntBits(mode.vsyncRate);
        }

        public String toString() {
            return "DisplayModeRecord{mMode=" + mMode + "}";
        }
    }

    public static class Injector {
        // Native callback.
        @SuppressWarnings("unused")
        private ProxyDisplayEventReceiver mReceiver;
        public void setDisplayEventListenerLocked(Looper looper, DisplayEventListener listener) {
            mReceiver = new ProxyDisplayEventReceiver(looper, listener);
        }
        public SurfaceControlProxy getSurfaceControlProxy() {
            return new SurfaceControlProxy();
        }

        public DisplayDeviceConfig createDisplayDeviceConfig(Context context,
                long physicalDisplayId, boolean isFirstDisplay, DisplayManagerFlags flags) {
            return DisplayDeviceConfig.create(context, physicalDisplayId, isFirstDisplay, flags);
        }
    }

    public interface DisplayEventListener {
        void onHotplug(long timestampNanos, long physicalDisplayId, boolean connected);
        void onHotplugConnectionError(long timestampNanos, int connectionError);
        void onModeChanged(long timestampNanos, long physicalDisplayId, int modeId,
                long renderPeriod);
        void onFrameRateOverridesChanged(long timestampNanos, long physicalDisplayId,
                DisplayEventReceiver.FrameRateOverride[] overrides);
        void onHdcpLevelsChanged(long physicalDisplayId, int connectedLevel, int maxLevel);

    }

    public static final class ProxyDisplayEventReceiver extends DisplayEventReceiver {
        private final DisplayEventListener mListener;
        ProxyDisplayEventReceiver(Looper looper, DisplayEventListener listener) {
            super(looper, VSYNC_SOURCE_APP,
                    EVENT_REGISTRATION_MODE_CHANGED_FLAG
                            | EVENT_REGISTRATION_FRAME_RATE_OVERRIDE_FLAG);
            mListener = listener;
        }

        @Override
        public void onHotplug(long timestampNanos, long physicalDisplayId, boolean connected) {
            mListener.onHotplug(timestampNanos, physicalDisplayId, connected);
        }

        @Override
        public void onHotplugConnectionError(long timestampNanos, int errorCode) {
            mListener.onHotplugConnectionError(timestampNanos, errorCode);
        }

        @Override
        public void onModeChanged(long timestampNanos, long physicalDisplayId, int modeId,
                long renderPeriod) {
            mListener.onModeChanged(timestampNanos, physicalDisplayId, modeId, renderPeriod);
        }

        @Override
        public void onFrameRateOverridesChanged(long timestampNanos, long physicalDisplayId,
                DisplayEventReceiver.FrameRateOverride[] overrides) {
            mListener.onFrameRateOverridesChanged(timestampNanos, physicalDisplayId, overrides);
        }

        @Override
        public void onHdcpLevelsChanged(long physicalDisplayId, int connectedLevel, int maxLevel) {
            mListener.onHdcpLevelsChanged(physicalDisplayId, connectedLevel, maxLevel);
        }
    }

    private final class LocalDisplayEventListener implements DisplayEventListener {
        @Override
        public void onHotplug(long timestampNanos, long physicalDisplayId, boolean connected) {
            synchronized (getSyncRoot()) {
                if (connected) {
                    tryConnectDisplayLocked(physicalDisplayId);
                } else {
                    tryDisconnectDisplayLocked(physicalDisplayId);
                }
            }
        }

        @Override
        public void onHotplugConnectionError(long timestampNanos, int connectionError) {
            if (DEBUG) {
                Slog.d(TAG, "onHotplugConnectionError("
                        + "timestampNanos=" + timestampNanos
                        + ", connectionError=" + connectionError + ")");
            }

            mDisplayNotificationManager.onHotplugConnectionError();
        }

        @Override
        public void onModeChanged(long timestampNanos, long physicalDisplayId, int modeId,
                long renderPeriod) {
            if (DEBUG) {
                Slog.d(TAG, "onModeChanged("
                        + "timestampNanos=" + timestampNanos
                        + ", physicalDisplayId=" + physicalDisplayId
                        + ", modeId=" + modeId
                        + ", renderPeriod=" + renderPeriod + ")");
            }
            synchronized (getSyncRoot()) {
                LocalDisplayDevice device = mDevices.get(physicalDisplayId);
                if (device == null) {
                    if (DEBUG) {
                        Slog.d(TAG, "Received mode change for unhandled physical display: "
                                + "physicalDisplayId=" + physicalDisplayId);
                    }
                    return;
                }
                float renderFrameRate = 1e9f / renderPeriod;
                device.onActiveDisplayModeChangedLocked(modeId, renderFrameRate);
            }
        }

        @Override
        public void onFrameRateOverridesChanged(long timestampNanos, long physicalDisplayId,
                DisplayEventReceiver.FrameRateOverride[] overrides) {
            if (DEBUG) {
                Slog.d(TAG, "onFrameRateOverrideChanged(timestampNanos=" + timestampNanos
                        + ", physicalDisplayId=" + physicalDisplayId + " overrides="
                        + Arrays.toString(overrides) + ")");
            }
            synchronized (getSyncRoot()) {
                LocalDisplayDevice device = mDevices.get(physicalDisplayId);
                if (device == null) {
                    if (DEBUG) {
                        Slog.d(TAG, "Received frame rate override event for unhandled physical"
                                + " display: physicalDisplayId=" + physicalDisplayId);
                    }
                    return;
                }
                device.onFrameRateOverridesChanged(overrides);
            }
        }

        @Override
        public void onHdcpLevelsChanged(long physicalDisplayId, int connectedLevel, int maxLevel) {
            if (DEBUG) {
                Slog.d(TAG, "onHdcpLevelsChanged(physicalDisplayId=" + physicalDisplayId
                        + ", connectedLevel=" + connectedLevel + ", maxLevel=" + maxLevel + ")");
            }
            synchronized (getSyncRoot()) {
                LocalDisplayDevice device = mDevices.get(physicalDisplayId);
                if (device == null) {
                    if (DEBUG) {
                        Slog.d(TAG, "Received hdcp levels change for unhandled physical display: "
                                + "physicalDisplayId=" + physicalDisplayId);
                    }
                    return;
                }

                device.onHdcpLevelsChangedLocked(connectedLevel, maxLevel);
            }
        }
    }

    @VisibleForTesting
    public static class SurfaceControlProxy {
        public SurfaceControl.DynamicDisplayInfo getDynamicDisplayInfo(long displayId) {
            return SurfaceControl.getDynamicDisplayInfo(displayId);
        }

        public long[] getPhysicalDisplayIds() {
            return DisplayControl.getPhysicalDisplayIds();
        }

        public IBinder getPhysicalDisplayToken(long physicalDisplayId) {
            return DisplayControl.getPhysicalDisplayToken(physicalDisplayId);
        }

        public SurfaceControl.StaticDisplayInfo getStaticDisplayInfo(long displayId) {
            return SurfaceControl.getStaticDisplayInfo(displayId);
        }

        public SurfaceControl.DesiredDisplayModeSpecs getDesiredDisplayModeSpecs(
                IBinder displayToken) {
            return SurfaceControl.getDesiredDisplayModeSpecs(displayToken);
        }

        public boolean setDesiredDisplayModeSpecs(IBinder token,
                SurfaceControl.DesiredDisplayModeSpecs specs) {
            return SurfaceControl.setDesiredDisplayModeSpecs(token, specs);
        }

        public void setDisplayPowerMode(IBinder displayToken, int mode) {
            SurfaceControl.setDisplayPowerMode(displayToken, mode);
        }

        public boolean setActiveColorMode(IBinder displayToken, int colorMode) {
            return SurfaceControl.setActiveColorMode(displayToken, colorMode);
        }

        public boolean getBootDisplayModeSupport() {
            Trace.traceBegin(TRACE_TAG_WINDOW_MANAGER, "getBootDisplayModeSupport");
            try {
                return SurfaceControl.getBootDisplayModeSupport();
            } finally {
                Trace.traceEnd(TRACE_TAG_WINDOW_MANAGER);
            }
        }

        public void setBootDisplayMode(IBinder displayToken, int modeId) {
            SurfaceControl.setBootDisplayMode(displayToken, modeId);
        }

        public void clearBootDisplayMode(IBinder displayToken) {
            SurfaceControl.clearBootDisplayMode(displayToken);
        }

        public void setAutoLowLatencyMode(IBinder displayToken, boolean on) {
            SurfaceControl.setAutoLowLatencyMode(displayToken, on);

        }

        public void setGameContentType(IBinder displayToken, boolean on) {
            SurfaceControl.setGameContentType(displayToken, on);
        }

        public boolean getDisplayBrightnessSupport(IBinder displayToken) {
            return SurfaceControl.getDisplayBrightnessSupport(displayToken);
        }

        public boolean setDisplayBrightness(IBinder displayToken, float brightness) {
            return SurfaceControl.setDisplayBrightness(displayToken, brightness);
        }

        public boolean setDisplayBrightness(IBinder displayToken, float sdrBacklight,
                float sdrNits, float displayBacklight, float displayNits) {
            return SurfaceControl.setDisplayBrightness(displayToken, sdrBacklight, sdrNits,
                    displayBacklight, displayNits);
        }
    }

    static class BacklightAdapter {
        private final IBinder mDisplayToken;
        private final LogicalLight mBacklight;
        private final boolean mUseSurfaceControlBrightness;
        private final SurfaceControlProxy mSurfaceControlProxy;
        private final boolean mIsFirstDisplay;

        private boolean mForceSurfaceControl = false;

        /**
         * GammaOS: Ensure split brightness polling/callbacks are live even before any brightness
         * transactions occur.
         */
        static void initGammaSplitBrightness() {
            GammaSplitBacklight.initIfNeeded();
        }
        private volatile int mLastPowerState = Display.STATE_UNKNOWN;

        void onPowerStateChanged(int state) {
            mLastPowerState = state;
            if (GammaSplitBacklight.isEnabled()) {
                final int slot = mIsFirstDisplay ? 0 : 1;
                // If display is entering OFF/DOZE_SUSPEND, explicitly shut the backlight down.
                if (state == Display.STATE_OFF || state == Display.STATE_DOZE_SUSPEND) {
                    GammaSplitBacklight.setBacklight(slot, /*linear*/0f, /*allowOff*/true);
                }
            } else if (!mIsFirstDisplay) {
                gammaSecondaryBacklightOnPower(state);
            }
        }

        // GammaOS: with split brightness off the backlight goes through the lights HAL, which
        // drives only the primary panel; the second panel's backlight node is written by the
        // nano processes and the control centre while the screen is on, and nobody turned it
        // off for sleep (RP Duo Lite: the bottom panel stayed lit behind a sleeping device in
        // every SurfaceFlinger app). Turn the node off with the display and put the level back
        // when it comes on, unless something already relit it.
        //
        // At boot nobody has written the node at all: the RP Duo Lite's sec-bl-uart driver
        // registers the bottom backlight at 0 and skips its initial update, so in the launcher
        // (SurfaceFlinger) mode the bottom panel came up dark after every reboot and only lit
        // once the secondary home happened to run its own sleep/wake restore. When the panel
        // turns ON with the node still at 0 and nothing saved, mirror the primary panel's level
        // (one slider drives both panels with split brightness off). The primary is lit by the
        // lights HAL a little after its own ON, and at boot it sits at the boot animation's
        // full level until the HAL applies the user's setting a few seconds later, so keep
        // following the primary for a few seconds rather than copying it once (a copy taken
        // during the boot animation left the bottom panel at 255 against a top at 27).
        private int mGammaSecondaryBlSaved = -1;
        private int mGammaSecondaryBlRetries;
        private static final int GAMMA_SECONDARY_BL_RETRIES = 120;   // x 500 ms = 60 s
        private static final long GAMMA_SECONDARY_BL_RETRY_MS = 500;

        private void gammaSecondaryBacklightOnPower(int state) {
            final String dir = android.os.SystemProperties.get(
                    "persist.gammaos.multidisplay.split_brightness.d1.path", "");
            if (dir.isEmpty()) return;
            final java.io.File node = new java.io.File(dir, "brightness");
            try {
                if (state == Display.STATE_OFF || state == Display.STATE_DOZE_SUSPEND) {
                    mGammaSecondaryBlRetries = 0;
                    mGammaSecondaryBlFollowed = -1;
                    final int cur = gammaReadSysfsInt(node);
                    if (cur > 0) mGammaSecondaryBlSaved = cur;
                    android.os.FileUtils.stringToFile(node, "0");
                } else if (state == Display.STATE_ON) {
                    mGammaSecondaryBlRetries = GAMMA_SECONDARY_BL_RETRIES;
                    gammaSecondaryBacklightLight(node);
                }
            } catch (Exception e) {
                Slog.w(TAG, "GammaOS: secondary backlight " + node + ": " + e.getMessage());
            }
        }

        private int mGammaSecondaryBlFollowed = -1;   // level this code wrote while following

        private void gammaSecondaryBacklightLight(java.io.File node) {
            if (mLastPowerState != Display.STATE_ON) return;
            try {
                final int cur = gammaReadSysfsInt(node);
                if (mGammaSecondaryBlSaved > 0) {
                    // Wake from sleep: put the pre-sleep level back once, unless already lit.
                    if (cur == 0) {
                        android.os.FileUtils.stringToFile(node,
                                Integer.toString(mGammaSecondaryBlSaved));
                        Slog.i(TAG, "GammaOS: secondary backlight " + node + " restored to "
                                + mGammaSecondaryBlSaved);
                    }
                    return;
                }
                // Boot: nothing saved. Follow the primary while the window lasts, but only
                // over a node that is still 0 or holds the level this code wrote last, so a
                // slider drag is never overridden. A node that went back to 0 while the
                // primary stayed where we matched it was turned off on purpose (the secondary
                // home's idle dim): leave it. Once the primary has left its full boot level
                // the user's setting has been applied and the follow is complete.
                final int level = gammaPrimaryBacklightLevel(node);
                if (cur == 0 && mGammaSecondaryBlFollowed > 0 && level == mGammaSecondaryBlFollowed) {
                    return;
                }
                if (cur != 0 && cur != mGammaSecondaryBlFollowed) {
                    return;   // someone else owns the level now
                }
                if (level > 0 && level != cur) {
                    android.os.FileUtils.stringToFile(node, Integer.toString(level));
                    mGammaSecondaryBlFollowed = level;
                    Slog.i(TAG, "GammaOS: secondary backlight " + node + " lit at " + level);
                }
                if (level > 0 && !gammaPrimaryAtMax()) return;   // settled on the user's level
            } catch (Exception e) {
                Slog.w(TAG, "GammaOS: secondary backlight " + node + ": " + e.getMessage());
                return;
            }
            if (--mGammaSecondaryBlRetries > 0) {
                com.android.internal.os.BackgroundThread.getHandler().postDelayed(
                        () -> gammaSecondaryBacklightLight(node), GAMMA_SECONDARY_BL_RETRY_MS);
            } else if (gammaReadSysfsInt(node) == 0) {
                Slog.w(TAG, "GammaOS: secondary backlight " + node
                        + " still 0 and the primary never lit, giving up");
            }
        }

        /** The primary panel's current level, rescaled to the secondary node's range; 0 if dark. */
        private int gammaPrimaryBacklightLevel(java.io.File secondaryNode) {
            final String d0 = android.os.SystemProperties.get(
                    "persist.gammaos.multidisplay.split_brightness.d0.path", "");
            if (d0.isEmpty()) return 0;
            final int cur = gammaReadSysfsInt(new java.io.File(d0, "brightness"));
            if (cur <= 0) return 0;
            final int max0 = gammaReadSysfsInt(new java.io.File(d0, "max_brightness"));
            final int max1 = gammaReadSysfsInt(
                    new java.io.File(secondaryNode.getParentFile(), "max_brightness"));
            if (max0 <= 0 || max1 <= 0 || max0 == max1) return cur;
            return Math.max(1, Math.round(cur * (float) max1 / max0));
        }

        /** True while the primary panel still sits at its full (boot animation) level. */
        private boolean gammaPrimaryAtMax() {
            final String d0 = android.os.SystemProperties.get(
                    "persist.gammaos.multidisplay.split_brightness.d0.path", "");
            if (d0.isEmpty()) return false;
            final int cur = gammaReadSysfsInt(new java.io.File(d0, "brightness"));
            final int max0 = gammaReadSysfsInt(new java.io.File(d0, "max_brightness"));
            return cur > 0 && cur == max0;
        }

        private static int gammaReadSysfsInt(java.io.File node) {
            try {
                return Integer.parseInt(
                        android.os.FileUtils.readTextFile(node, 16, null).trim());
            } catch (Exception e) {
                return -1;
            }
        }

        /**
         * GammaOS split backlight brightness control.
         *
         * When enabled (via system properties), we bypass both SurfaceControl brightness and the
         * Lights HAL for backlight control and instead drive the configured sysfs backlight nodes
         * directly. This allows independent backlight control on multi-display devices even when
         * the underlying Lights HAL only exposes a single backlight.
         */
        private static final class GammaSplitBacklight {
            private static final String PROP_ENABLED =
                    "persist.gammaos.multidisplay.split_brightness";

            private static final String PROP_D0_PATH =
                    "persist.gammaos.multidisplay.split_brightness.d0.path";
            private static final String PROP_D1_PATH =
                    "persist.gammaos.multidisplay.split_brightness.d1.path";

            private static final String PROP_D0_MIN =
                    "persist.gammaos.multidisplay.split_brightness.d0.min";
            private static final String PROP_D0_MAX =
                    "persist.gammaos.multidisplay.split_brightness.d0.max";
            private static final String PROP_D1_MIN =
                    "persist.gammaos.multidisplay.split_brightness.d1.min";
            private static final String PROP_D1_MAX =
                    "persist.gammaos.multidisplay.split_brightness.d1.max";

            // Runtime status props (updated by system_server)
            private static final String PROP_D0_CUR =
                    "sys.gammaos.multidisplay.split_brightness.d0.cur";
            private static final String PROP_D0_CUR_MIN =
                    "sys.gammaos.multidisplay.split_brightness.d0.min";
            private static final String PROP_D0_CUR_MAX =
                    "sys.gammaos.multidisplay.split_brightness.d0.max";
            private static final String PROP_D1_CUR =
                    "sys.gammaos.multidisplay.split_brightness.d1.cur";
            private static final String PROP_D1_CUR_MIN =
                    "sys.gammaos.multidisplay.split_brightness.d1.min";
            private static final String PROP_D1_CUR_MAX =
                    "sys.gammaos.multidisplay.split_brightness.d1.max";
 
            // GammaOS: per-display override requests (written by SystemUI).
            // When split-brightness is enabled, we ignore mirrored/global writes for the
            // secondary panel and only apply values explicitly requested via this property.
            private static final String PROP_D1_OVERRIDE =
                    "sys.gammaos.multidisplay.split_brightness.d1.override";

            // GammaOS: persist last-known split brightness values so toggling can restore them.
            private static final String PROP_LAST_D0 =
                    "persist.gammaos.multidisplay.split_brightness.d0.last";
            private static final String PROP_LAST_D1 =
                    "persist.gammaos.multidisplay.split_brightness.d1.last";
            private static final int DEFAULT_UNKNOWN_BRIGHTNESS = 120;

            // Cached enabled state to detect toggles in property callbacks.
            private static boolean sLastEnabled = SystemProperties.getBoolean(PROP_ENABLED, false);
 
            private static final long OVERRIDE_POLL_MS = 100;
            private static HandlerThread sWorkerThread;
            private static android.os.Handler sWorker;
            private static boolean sWorkerRunning;

            private static final int[] sLastOverride = new int[] { Integer.MIN_VALUE, Integer.MIN_VALUE };

            private static boolean sPropCallbackRegistered = false;

            // Safe defaults for typical GammaOS GSI multi-display devices.
            private static final String DEFAULT_D0_PATH = "/sys/class/backlight/backlight";
            private static final String DEFAULT_D1_PATH = "/sys/class/backlight/backlight1";

            private static final boolean[] sLoggedWriteFailure = new boolean[] { false, false };

            private static final Config[] sCachedConfigs = new Config[] { null, null };
            private static final String[] sCachedSignatures = new String[] { null, null };

            static boolean isEnabled() {
                return SystemProperties.getBoolean(PROP_ENABLED, false);
            }
  
            static void initIfNeeded() {
                ensurePropCallbackRegistered();
                // Keep a lightweight poller running so toggles/overrides take effect even when
                // no one calls SystemProperties.reportSyspropChanged() (e.g. adb setprop).
                ensureWorker();
                // Apply current enabled state immediately.
                handleToggleIfNeeded(/*force*/true);
                if (isEnabled()) {
                    applySecondaryOverrideIfNeeded(/*force*/true);
                }
            }

            private static void handleToggleIfNeeded(boolean force) {
                final boolean enabled = isEnabled();
                if (!force && enabled == sLastEnabled) return;
                final boolean wasEnabled = sLastEnabled;
                sLastEnabled = enabled;
                if (enabled) {
                    ensureWorker();
                    applySplitOnEnable(wasEnabled);
                } else {
                    applySplitOnDisable(wasEnabled);
                }
            }

            private static int clampUserValue(int v) {
                if (v < 1 || v > 255) return DEFAULT_UNKNOWN_BRIGHTNESS;
                return v;
            }

            private static void applySplitOnEnable(boolean wasEnabled) {
                int d0 = SystemProperties.getInt(PROP_LAST_D0, DEFAULT_UNKNOWN_BRIGHTNESS);
                int d1 = SystemProperties.getInt(PROP_LAST_D1, DEFAULT_UNKNOWN_BRIGHTNESS);
                d0 = clampUserValue(d0);
                d1 = clampUserValue(d1);

                // Apply immediately.
                applySlotValue(0, d0, /*allowOff*/false, /*persist*/true);
                SystemProperties.set(PROP_D1_OVERRIDE, Integer.toString(d1));
                applySecondaryOverrideIfNeeded(/*force*/true);
            }

            private static void applySplitOnDisable(boolean wasEnabled) {
                // Only a real enabled -> disabled transition needs the panels unified.
                // At boot (initIfNeeded forces this path with split off) nothing has
                // driven the panels through split mode yet, and there is no known
                // level: the old code fell through to DEFAULT_UNKNOWN_BRIGHTNESS and
                // wrote 120 to both backlight nodes, a visible flash to 47% between
                // the early nano level and the framework's own brightness.
                if (!wasEnabled) return;
                int d0 = SystemProperties.getInt(PROP_D0_CUR, -1);
                if (d0 < 1 || d0 > 255) {
                    d0 = SystemProperties.getInt(PROP_LAST_D0, DEFAULT_UNKNOWN_BRIGHTNESS);
                }
                d0 = clampUserValue(d0);

                // Clear override so secondary is no longer independently driven.
                SystemProperties.set(PROP_D1_OVERRIDE, "-1");
                sLastOverride[1] = Integer.MIN_VALUE;

                // Unify both panels WITHOUT overwriting last-known split values.
                applySlotValue(0, d0, /*allowOff*/false, /*persist*/false);
                applySlotValue(1, d0, /*allowOff*/false, /*persist*/false);
            }

            private static void persistLast(int slot, int v) {
                if (v < 1 || v > 255) return;
                SystemProperties.set(slot == 0 ? PROP_LAST_D0 : PROP_LAST_D1, Integer.toString(v));
            }

            private static void applySlotValue(int slot, int value, boolean allowOff, boolean persist) {
                final Config cfg = getConfig(slot);
                if (cfg == null) return;
                int v = value;
                if (v <= 0) {
                    if (!allowOff) v = cfg.min;
                } else {
                    v = clamp(v, cfg.min, cfg.max);
                }
                if (!writeInt(cfg.brightnessFile, v, slot)) return;
                if (cfg.blPowerFile != null) {
                    writeIntNoLog(cfg.blPowerFile, (v == 0) ? 1 : 0);
                }
                SystemProperties.set(cfg.curProp, Integer.toString(v));
                SystemProperties.set(cfg.minProp, Integer.toString(cfg.min));
                SystemProperties.set(cfg.maxProp, Integer.toString(cfg.max));
                if (persist && v != 0) persistLast(slot, v);
            }

            private static void ensureWorker() {
                if (sWorkerThread == null) {
                    sWorkerThread = new HandlerThread("GammaSplitBacklight");
                    sWorkerThread.start();
                    sWorker = new android.os.Handler(sWorkerThread.getLooper());
                }
                if (!sWorkerRunning) {
                    sWorkerRunning = true;
                    sWorker.post(sPollRunnable);
                }
            }

            private static final Runnable sPollRunnable = new Runnable() {
               @Override
               public void run() {
                   try {
                       // Detect enable/disable transitions even if SystemProperties callbacks are
                       // not delivered (e.g. adb setprop without reportSyspropChanged).
                       handleToggleIfNeeded(/*force*/false);

                       if (isEnabled()) {
                           // Always apply override on a fixed cadence so it is "real time" even if
                           // system property change callbacks do not fire reliably on this target.
                           applySecondaryOverrideIfNeeded(/*force*/false);
                       }
                   } catch (Throwable t) {
                       // Never crash system_server due to a vendor backlight quirk.
                   } finally {
                       if (sWorker != null) {
                           sWorker.postDelayed(this, OVERRIDE_POLL_MS);
                       }
                   }
               }
           };

            private static void ensurePropCallbackRegistered() {
                if (sPropCallbackRegistered) return;
                sPropCallbackRegistered = true;
                sLastEnabled = isEnabled();
                if (isEnabled()) {
                    ensureWorker();
                }
                // Apply initial state immediately.
                handleToggleIfNeeded(/*force*/true);
                SystemProperties.addChangeCallback(() -> {
                    // Detect enable/disable toggle and apply expected behavior immediately.
                    handleToggleIfNeeded(/*force*/false);
                    if (!isEnabled()) return;
                    // Apply secondary override immediately when SystemUI changes it.
                    applySecondaryOverrideIfNeeded(/*force*/false);
                });
            }

            static boolean setBacklight(int slot, float linearBacklight) {
                return setBacklight(slot, linearBacklight, /*allowOff*/false);
            }

            static boolean setBacklight(int slot, float linearBacklight, boolean allowOff) {
                ensurePropCallbackRegistered();
                if (isEnabled()) {
                    ensureWorker();
                    applySecondaryOverrideIfNeeded(/*force*/false);
                }
 

                final Config cfg = getConfig(slot);
                if (cfg == null) {
                    return false;
                }

                float clamped = linearBacklight;
                if (clamped < 0f) clamped = 0f;
                if (clamped > 1f) clamped = 1f;

                // In split mode: do not allow user-driven brightness to reach 0 (screen-off).
                // Only allow a 0 write when the display is intentionally going OFF (sleep/doze suspend).
                final boolean turningOff = allowOff && (clamped <= 0f);
 
                // GammaOS split mode contract:
                //  - Slot 0 follows the normal brightness pipeline (global brightness).
                //  - Slot 1 (secondary panel) is ONLY driven by explicit override requests from
                //    SystemUI (PROP_D1_OVERRIDE). Mirrored/global writes are ignored so the
                //    primary slider cannot affect the secondary backlight.
                if (slot == 1 && !turningOff) {
                    final int override = SystemProperties.getInt(PROP_D1_OVERRIDE, -1);
                    if (override < 0) {
                        // No explicit override: keep current secondary backlight unchanged.
                        return true;
                    }

                    int v = override;
                    // Clamp to [min..max] and never allow 0 from user slider.
                    if (v <= 0) v = cfg.min;
                    v = clamp(v, cfg.min, cfg.max);

                    if (!writeInt(cfg.brightnessFile, v, slot)) {
                        return false;
                    }
                    if (cfg.blPowerFile != null) {
                        writeIntNoLog(cfg.blPowerFile, (v == 0) ? 1 : 0);
                    }
                    SystemProperties.set(cfg.curProp, Integer.toString(v));
                    SystemProperties.set(cfg.minProp, Integer.toString(cfg.min));
                    SystemProperties.set(cfg.maxProp, Integer.toString(cfg.max));
                    if (v != 0) { persistLast(1, v); }
                    sLastOverride[1] = override;
                    return true;
                }

                int value;

                if (turningOff) {
                    value = 0;
                } else {
                    value = Math.round(cfg.min + clamped * (cfg.max - cfg.min));
                    value = clamp(value, cfg.min, cfg.max);
                }
 
                // Clamp and apply. For non-zero values, enforce min.
                if (value != 0) {
                    value = clamp(value, cfg.min, cfg.max);
                    // Ensure user-driven writes never reach 0. (min is 1 by policy)
                    if (value <= 0) value = cfg.min;
                }

                if (!writeInt(cfg.brightnessFile, value, slot)) {
                    return false;
                }
 
                // Best-effort: also drive bl_power for panels that rely on it for power gating.
                // 0 = on, 1 = off.
                if (cfg.blPowerFile != null) {
                    if (turningOff) {
                        writeIntNoLog(cfg.blPowerFile, 1);
                    } else {
                        writeIntNoLog(cfg.blPowerFile, 0);
                    }
                }

                // Export runtime values for SystemUI / debugging.
                SystemProperties.set(cfg.curProp, Integer.toString(value));
                SystemProperties.set(cfg.minProp, Integer.toString(cfg.min));
                SystemProperties.set(cfg.maxProp, Integer.toString(cfg.max));
                if (value != 0) { persistLast(slot, value); }
                return true;
            }

            private static int clamp(int value, int min, int max) {
                return (value < min) ? min : ((value > max) ? max : value);
            }
 
            private static void applySecondaryOverrideIfNeeded(boolean force) {
                final int override = SystemProperties.getInt(PROP_D1_OVERRIDE, Integer.MIN_VALUE);
                if (!force && override == sLastOverride[1]) {
                    return;
                }
                sLastOverride[1] = override;
                if (override == Integer.MIN_VALUE || override < 0) {
                    // Override cleared: do not force any value.
                    return;
                }
                final Config cfg = getConfig(1);
                if (cfg == null) {
                    return;
                }
                int value = override;
                // Treat 0 as explicit off, otherwise enforce min/max.
                if (value <= 0) value = cfg.min;
                value = clamp(value, cfg.min, cfg.max);
                if (!writeInt(cfg.brightnessFile, value, 1)) {
                    return;
                }
                if (cfg.blPowerFile != null) {
                    writeIntNoLog(cfg.blPowerFile, (value == 0) ? 1 : 0);
                }
                SystemProperties.set(cfg.curProp, Integer.toString(value));
                SystemProperties.set(cfg.minProp, Integer.toString(cfg.min));
                SystemProperties.set(cfg.maxProp, Integer.toString(cfg.max));
                if (value != 0) {
                    persistLast(1, value);
                }
            }

            @Nullable
            private static Config getConfig(int slot) {
                final boolean isSlot0 = (slot == 0);

                final String pathProp = isSlot0 ? PROP_D0_PATH : PROP_D1_PATH;
                final String minProp = isSlot0 ? PROP_D0_MIN : PROP_D1_MIN;
                final String maxProp = isSlot0 ? PROP_D0_MAX : PROP_D1_MAX;

                final String defaultPath = isSlot0 ? DEFAULT_D0_PATH : DEFAULT_D1_PATH;
                final String dirOrFile = SystemProperties.get(pathProp, defaultPath);
                if (dirOrFile == null || dirOrFile.isEmpty()) {
                    if (slot >= 0 && slot < sCachedConfigs.length) {
                        sCachedConfigs[slot] = null;
                        sCachedSignatures[slot] = null;
                    }
                    return null;
                }

                final int min = Math.max(1, SystemProperties.getInt(minProp, 1));
                final int maxOverride = SystemProperties.getInt(maxProp, -1);

                final String signature = dirOrFile + "|" + min + "|" + maxOverride;
                if (slot >= 0 && slot < sCachedConfigs.length) {
                    final Config cached = sCachedConfigs[slot];
                    if (cached != null && signature.equals(sCachedSignatures[slot])) {
                        return cached;
                    }
                }

                final File brightnessFile = resolveBrightnessFile(dirOrFile);
                if (brightnessFile == null) {
                    if (slot >= 0 && slot < sCachedConfigs.length) {
                        sCachedConfigs[slot] = null;
                        sCachedSignatures[slot] = signature;
                    }
                    return null;
                }

                int max = maxOverride;
                if (max <= 0) {
                    max = readInt(resolveMaxBrightnessFile(dirOrFile), 255);
                }
                if (max < min) {
                    max = min;
                }

                final String curProp = isSlot0 ? PROP_D0_CUR : PROP_D1_CUR;
                final String curMinProp = isSlot0 ? PROP_D0_CUR_MIN : PROP_D1_CUR_MIN;
                final String curMaxProp = isSlot0 ? PROP_D0_CUR_MAX : PROP_D1_CUR_MAX;

                final File blPowerFile = resolveBlPowerFile(dirOrFile);

                final Config cfg = new Config(brightnessFile, blPowerFile, min, max, curProp, curMinProp, curMaxProp);
                if (slot >= 0 && slot < sCachedConfigs.length) {
                    sCachedConfigs[slot] = cfg;
                    sCachedSignatures[slot] = signature;
                }
                if (slot >= 0 && slot < sLoggedWriteFailure.length) {
                    // Allow logging again after a configuration change.
                    sLoggedWriteFailure[slot] = false;
                }
                return cfg;
            }

            @Nullable
            private static File resolveBrightnessFile(String dirOrFile) {
                final File f = new File(dirOrFile);
                if (dirOrFile.endsWith("/brightness")) {
                    return f;
                }
                return new File(f, "brightness");
            }

            private static File resolveMaxBrightnessFile(String dirOrFile) {
                final File f = new File(dirOrFile);
                if (dirOrFile.endsWith("/brightness")) {
                    final File parent = f.getParentFile();
                    return parent != null ? new File(parent, "max_brightness") : f;
                }
                return new File(f, "max_brightness");
            }
 
            private static File resolveBlPowerFile(String dirOrFile) {
                final File f = new File(dirOrFile);
                if (dirOrFile.endsWith("/brightness")) {
                    final File parent = f.getParentFile();
                    return parent != null ? new File(parent, "bl_power") : null;
                }
                return new File(f, "bl_power");
            }

            private static void writeIntNoLog(File file, int value) {
                if (file == null) return;
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    final String s = Integer.toString(value);
                    fos.write(s.getBytes());
                    fos.flush();
                } catch (IOException ignored) {
                    // Best-effort only.
                }
            }
 
            private static int readInt(File file, int def) {
                if (file == null) return def;
                BufferedReader reader = null;
                try {
                    reader = new BufferedReader(new FileReader(file));
                    final String line = reader.readLine();
                    if (line == null) return def;
                    return Integer.parseInt(line.trim());
                } catch (IOException | NumberFormatException e) {
                    return def;
                } finally {
                    if (reader != null) {
                        try { reader.close(); } catch (IOException ignored) { }
                    }
                }
            }

            private static boolean writeInt(File file, int value, int slot) {
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    final String s = Integer.toString(value);
                    fos.write(s.getBytes());
                    fos.flush();
                    return true;
                } catch (IOException e) {
                    if (slot >= 0 && slot < sLoggedWriteFailure.length
                            && !sLoggedWriteFailure[slot]) {
                        sLoggedWriteFailure[slot] = true;
                        Slog.w(TAG, "Gamma split backlight: failed to write " + value
                                + " to " + file, e);
                    }
                    return false;
                }
            }

            private static final class Config {
                final File brightnessFile;
                @Nullable final File blPowerFile;
                final int min;
                final int max;
                final String curProp;
                final String minProp;
                final String maxProp;

                Config(File brightnessFile, @Nullable File blPowerFile, int min, int max,
                        String curProp, String minProp, String maxProp) {
                    this.brightnessFile = brightnessFile;
                    this.blPowerFile = blPowerFile;
                    this.min = min;
                    this.max = max;
                    this.curProp = curProp;
                    this.minProp = minProp;
                    this.maxProp = maxProp;
                }
            }
        }

        /**
         * @param displayToken Token for display associated with this backlight.
         * @param isFirstDisplay {@code true} if it is the first display.
         */
        BacklightAdapter(IBinder displayToken, boolean isFirstDisplay,
                SurfaceControlProxy surfaceControlProxy) {
            mDisplayToken = displayToken;
            mSurfaceControlProxy = surfaceControlProxy;
            mIsFirstDisplay = isFirstDisplay;

            mUseSurfaceControlBrightness = mSurfaceControlProxy
                    .getDisplayBrightnessSupport(mDisplayToken);

            if (!mUseSurfaceControlBrightness && isFirstDisplay) {
                LightsManager lights = LocalServices.getService(LightsManager.class);
                mBacklight = lights.getLight(LightsManager.LIGHT_ID_BACKLIGHT);
            } else {
                mBacklight = null;
            }

            // GammaOS: initialize split brightness plumbing early so d1 override applies immediately.
            GammaSplitBacklight.initIfNeeded();
        }

        // Set backlight within min and max backlight values
        void setBacklight(float sdrBacklight, float sdrNits, float backlight, float nits) {
            if (mIsFirstDisplay) {
                mGammaLastSdr = sdrBacklight;
                mGammaLastSdrNits = sdrNits;
                mGammaLastBacklight = backlight;
                mGammaLastNits = nits;
                gammaScheduleBootProbe();
            }
            // GammaOS split mode: bypass HAL and drive sysfs directly per display.
            if (GammaSplitBacklight.isEnabled()) {
                // Split mode: always bypass SurfaceControl brightness and Lights HAL.
                final int slot = mIsFirstDisplay ? 0 : 1;
                // If the write fails, we still do not fall back to HAL (split mode must own
                // backlight control to prevent vendor HAL from mirroring both panels).
                GammaSplitBacklight.setBacklight(slot, backlight);
                return;
            }

            if (mUseSurfaceControlBrightness || mForceSurfaceControl) {
                if (BrightnessSynchronizer.floatEquals(
                        sdrBacklight, PowerManager.BRIGHTNESS_INVALID_FLOAT)) {
                    mSurfaceControlProxy.setDisplayBrightness(mDisplayToken, backlight);
                } else {
                    mSurfaceControlProxy.setDisplayBrightness(mDisplayToken, sdrBacklight, sdrNits,
                            backlight, nits);
                }
            } else if (mBacklight != null) {
                mBacklight.setBrightness(backlight);
            }
            if (mIsFirstDisplay) gammaMirrorToSecondary(backlight);
        }

        // GammaOS: on the RP Duo Lite's first boot after a system flash the top panel's first
        // mode set came 72 s into boot, while the DSI panel still ran the bootloader's splash
        // configuration, and the kernel refused it as a mode switch on the first frame. From
        // then on the panel driver rejected every backlight update (EINVAL on the sysfs node,
        // NoResources from the composer): the top brightness was stuck until the first sleep
        // and wake power-cycled the panel. Probe once a few seconds after the first brightness
        // write by writing the node's own value back; if the kernel refuses it, do what the
        // wake does: power the display off and on through SurfaceFlinger and reapply the level.
        private float mGammaLastSdr, mGammaLastSdrNits, mGammaLastBacklight, mGammaLastNits;
        private boolean mGammaBootProbeScheduled;
        private boolean mGammaBootProbeDone;
        private static final long GAMMA_BOOT_PROBE_DELAY_MS = 4000;
        private static final int GAMMA_BOOT_PROBE_TRIES = 5;   // the node may read 0 before the HAL lands

        private void gammaScheduleBootProbe() {
            if (mGammaBootProbeDone || mGammaBootProbeScheduled) return;
            final String dir = android.os.SystemProperties.get(
                    "persist.gammaos.multidisplay.split_brightness.d0.path", "");
            if (dir.isEmpty()) {
                mGammaBootProbeDone = true;
                return;
            }
            mGammaBootProbeScheduled = true;
            com.android.internal.os.BackgroundThread.getHandler().postDelayed(
                    () -> gammaBootProbe(new java.io.File(dir, "brightness"),
                            GAMMA_BOOT_PROBE_TRIES), GAMMA_BOOT_PROBE_DELAY_MS);
        }

        private void gammaBootProbe(java.io.File node, int triesLeft) {
            if (mGammaBootProbeDone) return;
            if (mLastPowerState != Display.STATE_ON) {
                // Not a verdict while the display is off; try again later.
                if (triesLeft > 1) {
                    com.android.internal.os.BackgroundThread.getHandler().postDelayed(
                            () -> gammaBootProbe(node, triesLeft - 1), GAMMA_BOOT_PROBE_DELAY_MS);
                } else {
                    mGammaBootProbeDone = true;
                }
                return;
            }
            final int cur = gammaReadSysfsInt(node);
            if (cur <= 0) {
                if (triesLeft > 1) {
                    com.android.internal.os.BackgroundThread.getHandler().postDelayed(
                            () -> gammaBootProbe(node, triesLeft - 1), GAMMA_BOOT_PROBE_DELAY_MS);
                } else {
                    mGammaBootProbeDone = true;
                }
                return;
            }
            mGammaBootProbeDone = true;
            try {
                android.os.FileUtils.stringToFile(node, Integer.toString(cur));
                Slog.i(TAG, "GammaOS: primary backlight probe ok at " + cur);
                return;
            } catch (java.io.IOException e) {
                final String msg = String.valueOf(e.getMessage());
                if (!msg.contains("EINVAL") && !msg.contains("Invalid argument")) {
                    Slog.i(TAG, "GammaOS: primary backlight probe not possible: " + msg);
                    return;
                }
                Slog.w(TAG, "GammaOS: primary backlight refuses updates after boot (" + msg
                        + "), power-cycling the display once");
            }
            try {
                mSurfaceControlProxy.setDisplayPowerMode(mDisplayToken, SurfaceControl.POWER_MODE_OFF);
                android.os.SystemClock.sleep(300);
                mSurfaceControlProxy.setDisplayPowerMode(mDisplayToken, SurfaceControl.POWER_MODE_NORMAL);
                android.os.SystemClock.sleep(200);
                setBacklight(mGammaLastSdr, mGammaLastSdrNits, mGammaLastBacklight, mGammaLastNits);
                android.os.SystemClock.sleep(500);
                android.os.FileUtils.stringToFile(node, Integer.toString(gammaReadSysfsInt(node)));
                Slog.i(TAG, "GammaOS: primary backlight accepts updates after the power cycle");
            } catch (Exception e) {
                Slog.w(TAG, "GammaOS: primary backlight still refused after the power cycle: "
                        + e.getMessage());
            }
        }

        // GammaOS: with split brightness off, one slider drives both panels. The HAL and
        // SurfaceControl paths above only reach the primary panel (the second panel of the RP
        // Duo Lite has its own sysfs node that nothing else writes in normal Android mode, so
        // the system slider moved the top screen alone). Mirror the primary's linear level to
        // the second node, in that node's range. Display OFF/ON of the second panel is handled
        // by gammaSecondaryBacklightOnPower.
        private void gammaMirrorToSecondary(float backlight) {
            final String dir = android.os.SystemProperties.get(
                    "persist.gammaos.multidisplay.split_brightness.d1.path", "");
            if (dir.isEmpty() || Float.isNaN(backlight)) return;
            try {
                final java.io.File node = new java.io.File(dir, "brightness");
                int max = gammaReadSysfsInt(new java.io.File(dir, "max_brightness"));
                if (max <= 0) max = 255;
                // The same float to level conversion the lights HAL path applies to the primary
                // panel (1..255), rescaled to this node: rounding f * max instead left the bottom
                // panel one level below the top at most low steps, so a step could move one
                // panel and not the other.
                // Only BRIGHTNESS_OFF_FLOAT (negative) turns the panel off. 0.0 is the slider's
                // lowest position, which the primary panel shows at its lowest lit level: mapping
                // it to 0 switched the second backlight off at 0% while the first stayed lit.
                int level;
                if (backlight < 0f) {
                    level = 0;
                } else {
                    final float f = Math.min(1f, backlight);
                    final int level255 = BrightnessSynchronizer.brightnessFloatToInt(f);
                    level = max == 255 ? level255 : Math.round(level255 * (float) max / 255f);
                    if (level < 1) level = 1;
                }
                if (gammaReadSysfsInt(node) != level) {
                    android.os.FileUtils.stringToFile(node, Integer.toString(level));
                }
            } catch (Exception e) {
                Slog.w(TAG, "GammaOS: secondary backlight mirror: " + e.getMessage());
            }
        }

        void setForceSurfaceControl(boolean forceSurfaceControl) {
            mForceSurfaceControl = forceSurfaceControl;
        }

        @Override
        public String toString() {
            return "BacklightAdapter [useSurfaceControl=" + mUseSurfaceControlBrightness
                    + " (force_anyway? " + mForceSurfaceControl + ")"
                    + ", isFirstDisplay=" + mIsFirstDisplay
                    + ", backlight=" + mBacklight + "]";
        }
    }
}
