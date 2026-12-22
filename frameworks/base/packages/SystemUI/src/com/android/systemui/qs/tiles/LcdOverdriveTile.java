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

import java.io.File;

import javax.inject.Inject;

/**
 * Quick settings tile: LCD overdrive.
 *
 * The switch is persist.gammaos.overdrive.enable, written 1 / 0 as GammaOS Toolbox writes it and
 * as SurfaceFlinger and the nano programs read it; while the user has chosen nothing the
 * vendor's ro.gammaos.overdrive.default counts. The tile is there only where the vendor ships
 * overdrive profiles for its panels (/vendor/etc/gammaos/overdrive.conf).
 *
 * The tile never writes a setting on its own: it reads the properties when it is shown.
 **/
public class LcdOverdriveTile extends QSTileImpl<BooleanState> {

    public static final String TILE_SPEC = "lcdoverdrive";

    private static final String PROP_ENABLE = "persist.gammaos.overdrive.enable";
    private static final String PROP_DEFAULT = "ro.gammaos.overdrive.default";
    private static final String PROFILES = "/vendor/etc/gammaos/overdrive.conf";

    private final Icon mIconOn  = ResourceIcon.get(R.drawable.ic_qs_circle);
    private final Icon mIconOff = ResourceIcon.get(R.drawable.ic_add_circle);
    private final Receiver mReceiver = new Receiver();

    private boolean mOn;

    @Inject
    public LcdOverdriveTile(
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
        readProps();
        mReceiver.init();
    }

    @Override
    public boolean isAvailable() {
        return new File(PROFILES).exists();
    }

    /** Reads the switch; true when it differs from what the tile shows. */
    private boolean readProps() {
        String v = SystemProperties.get(PROP_ENABLE, "");
        if (v.isEmpty()) v = SystemProperties.get(PROP_DEFAULT, "0");
        final boolean on = "1".equals(v) || "true".equals(v);
        final boolean changed = on != mOn;
        mOn = on;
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
        mOn = !mOn;
        SystemProperties.set(PROP_ENABLE, mOn ? "1" : "0");
        if (Log.isLoggable("LcdOverdriveTile", Log.DEBUG)) {
            Log.d("LcdOverdriveTile", PROP_ENABLE + "=" + (mOn ? "1" : "0"));
        }
        refreshState();
    }

    @Override
    protected void handleUpdateState(BooleanState state, Object arg) {
        state.label = mContext.getString(R.string.quick_settings_lcd_overdrive_label);
        state.icon = mOn ? mIconOn : mIconOff;
        state.secondaryLabel = mContext.getString(
                mOn ? R.string.quick_settings_tile_on : R.string.quick_settings_tile_off);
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
        return mContext.getString(R.string.quick_settings_lcd_overdrive_label);
    }

    @Override
    public int getMetricsCategory() {
        return VIEW_UNKNOWN;
    }

    /**
     * Shows the property again after the screen went off and after boot: another program may
     * have changed it meanwhile.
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
