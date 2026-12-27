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

import android.os.SystemProperties;

/** GammaOS: whether SurfaceFlinger itself is inserting black frames. */
final class GammaBfi {

    /** The vendor strobes the backlight, so SurfaceFlinger inserts nothing. */
    private static final boolean VENDOR_STROBE =
            "vendor".equals(SystemProperties.get("ro.gammaos.bfi.backend", ""));

    private GammaBfi() {}

    /** An early wakeup would move SurfaceFlinger's timing under its own black frames. */
    static boolean isColorTransformActive() {
        return !VENDOR_STROBE
                && SystemProperties.getBoolean("persist.gammaos.bfi.enable", false)
                && "ctm".equals(SystemProperties.get("persist.gammaos.bfi.mode", "ctm"));
    }
}
