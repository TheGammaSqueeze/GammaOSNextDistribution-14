/*
 * Copyright (C) 2016 The CyanogenMod Project
 * Copyright (c) 2017 The LineageOS Project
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

package com.android.systemui.qs.tiles;

import static com.android.internal.logging.MetricsLogger.VIEW_UNKNOWN;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemProperties;
import android.service.quicksettings.Tile;
import android.util.Log;
import android.view.View;

import androidx.annotation.Nullable;

import com.android.internal.logging.MetricsLogger;
import com.android.systemui.R;
import com.android.systemui.dagger.qualifiers.Background;
import com.android.systemui.dagger.qualifiers.Main;
import com.android.systemui.plugins.ActivityStarter;
import com.android.systemui.plugins.FalsingManager;
import com.android.systemui.plugins.qs.QSTile.BooleanState;
import com.android.systemui.plugins.qs.QSTile.Icon;
import com.android.systemui.plugins.statusbar.StatusBarStateController;
import com.android.systemui.qs.QSHost;
import com.android.systemui.qs.QsEventLogger;
import com.android.systemui.qs.logging.QSLogger;
import com.android.systemui.qs.tileimpl.QSTileImpl;
import com.android.systemui.qs.tileimpl.QSTileImpl.ResourceIcon;

import javax.inject.Inject;

/**
 * Quick settings tile: BFI.
 *
 * The switch is persist.gammaos.bfi.enable, written true / false as GammaOS Toolbox writes it
 * (1 is read as on too). Where the vendor strobes the backlight (ro.gammaos.bfi.backend=vendor)
 * the tile also steps the strength, persist.gammaos.bfi.level, the dark share of each frame:
 * a tap goes Off, 25%, 50%, 75% and back to Off, and the level shows under the label. Elsewhere
 * a tap turns SurfaceFlinger's black frame insertion on and off.
 *
 * The tile never writes a setting on its own: it reads the properties when it is shown, so a
 * change made in the Toolbox or by a program is what it shows.
 **/
public class GlobalBFITile extends QSTileImpl<BooleanState> {

    public static final String TILE_SPEC = "globalbfi";

    private static final String PROP_ENABLE = "persist.gammaos.bfi.enable";
    private static final String PROP_LEVEL = "persist.gammaos.bfi.level";
    private static final String PROP_BACKEND = "ro.gammaos.bfi.backend";
    private static final int[] LEVELS = {25, 50, 75};
    private static final int DEFAULT_LEVEL = 50;

    private final Icon mIconOn  = ResourceIcon.get(R.drawable.ic_qs_circle);
    private final Icon mIconOff = ResourceIcon.get(R.drawable.ic_add_circle);
    private final Receiver mReceiver = new Receiver();
    private final boolean mVendorStrobe;

    private boolean mOn;
    private int mLevel = DEFAULT_LEVEL;

    @Inject
    public GlobalBFITile(
            QSHost host,
            QsEventLogger qsEventLogger,
            @Background Looper backgroundLooper,
            @Main Handler mainHandler,
            FalsingManager falsingManager,
            MetricsLogger metricsLogger,
            StatusBarStateController statusBarStateController,
            ActivityStarter activityStarter,
            QSLogger qsLogger
    ) {
        super(host, qsEventLogger, backgroundLooper, mainHandler, falsingManager, metricsLogger,
              statusBarStateController, activityStarter, qsLogger);
        mVendorStrobe = "vendor".equals(SystemProperties.get(PROP_BACKEND, ""));
        readProps();
        mReceiver.init();
    }

    /** Reads the switch and the level; true when either differs from what the tile shows. */
    private boolean readProps() {
        final String v = SystemProperties.get(PROP_ENABLE, "");
        final boolean on = "true".equals(v) || "1".equals(v);
        int level = SystemProperties.getInt(PROP_LEVEL, DEFAULT_LEVEL);
        if (level != 25 && level != 75) level = DEFAULT_LEVEL;
        final boolean changed = on != mOn || level != mLevel;
        mOn = on;
        mLevel = level;
        return changed;
    }

    @Override
    public BooleanState newTileState() {
        return new BooleanState();
    }

    @Override
    protected void handleDestroy() {
        super.handleDestroy();
        mReceiver.destroy();
    }

    @Override
    protected void handleSetListening(boolean listening) {
        super.handleSetListening(listening);
        if (listening && readProps()) refreshState();
    }

    @Override
    protected void handleClick(@Nullable View view) {
        readProps();
        if (!mVendorStrobe) {
            setOn(!mOn);
        } else if (!mOn) {
            setLevel(LEVELS[0]);
            setOn(true);
        } else if (mLevel >= LEVELS[LEVELS.length - 1]) {
            setOn(false);
        } else {
            int next = LEVELS[0];
            for (int l : LEVELS) {
                if (l > mLevel) {
                    next = l;
                    break;
                }
            }
            setLevel(next);
        }
        refreshState();
    }

    @Override
    protected void handleUpdateState(BooleanState state, Object arg) {
        state.label = mContext.getString(R.string.quick_settings_global_bfi_label);
        state.icon = mOn ? mIconOn : mIconOff;
        if (!mOn) {
            state.secondaryLabel = mContext.getString(R.string.quick_settings_tile_off);
        } else if (mVendorStrobe) {
            state.secondaryLabel = mLevel + "%";
        } else {
            state.secondaryLabel = mContext.getString(R.string.quick_settings_tile_on);
        }
        state.value = mOn;
        state.state = mOn ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE;
    }

    @Override
    public Intent getLongClickIntent() {
        return null;
    }

    @Override
    protected void handleLongClick(@Nullable View view) {
        // no-op: we intercept the long-press here
    }

    @Override
    public CharSequence getTileLabel() {
        return mContext.getString(R.string.quick_settings_global_bfi_label);
    }

    @Override
    public int getMetricsCategory() {
        return VIEW_UNKNOWN;
    }

    private void setOn(boolean on) {
        mOn = on;
        SystemProperties.set(PROP_ENABLE, on ? "true" : "false");
        if (Log.isLoggable("GlobalBFITile", Log.DEBUG)) {
            Log.d("GlobalBFITile", PROP_ENABLE + "=" + on);
        }
    }

    private void setLevel(int level) {
        mLevel = level;
        SystemProperties.set(PROP_LEVEL, Integer.toString(level));
        if (Log.isLoggable("GlobalBFITile", Log.DEBUG)) {
            Log.d("GlobalBFITile", PROP_LEVEL + "=" + level);
        }
    }

    /**
     * Shows the properties again after the screen went off and after boot: another program may
     * have changed them meanwhile.
     */
    private final class Receiver extends BroadcastReceiver {
        void init() {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_BOOT_COMPLETED);
            mContext.registerReceiver(this, filter, null, mHandler);
        }

        void destroy() {
            mContext.unregisterReceiver(this);
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (readProps()) refreshState();
        }
    }
}
