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

package com.android.settings.fuelgauge;

import android.content.Context;
import android.os.SystemProperties;

import com.android.settings.R;
import com.android.settings.core.TogglePreferenceController;

/**
 * Switches the console's battery LED between lit while charging and always dark. The vendor
 * reads the property, which the home's own Battery LED row and the Toolbox set as well.
 */
public class BatteryLedPreferenceController extends TogglePreferenceController {

    private static final String MODE_PROPERTY = "persist.gammaos.led_mode";
    private static final String HAS_LED_PROPERTY = "ro.gammaos.battery_led";

    public BatteryLedPreferenceController(Context context, String preferenceKey) {
        super(context, preferenceKey);
    }

    @Override
    public int getAvailabilityStatus() {
        return SystemProperties.getBoolean(HAS_LED_PROPERTY, false)
                ? AVAILABLE : UNSUPPORTED_ON_DEVICE;
    }

    @Override
    public boolean isChecked() {
        final String mode = SystemProperties.get(MODE_PROPERTY, "");
        return !"off".equals(mode) && !"false".equals(mode) && !"0".equals(mode);
    }

    @Override
    public boolean setChecked(boolean isChecked) {
        SystemProperties.set(MODE_PROPERTY, isChecked ? "charging" : "off");
        return true;
    }

    @Override
    public int getSliceHighlightMenuRes() {
        return R.string.menu_key_battery;
    }
}
