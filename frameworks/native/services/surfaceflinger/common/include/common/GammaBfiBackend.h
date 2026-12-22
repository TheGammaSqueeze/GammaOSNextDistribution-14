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

#pragma once

#include <string>

#include <android-base/properties.h>

namespace android {

// GammaOS BFI: who inserts the black frames.
//
// persist.gammaos.bfi.enable is the user's switch (GammaOS Toolbox, nano settings). By default
// SurfaceFlinger acts on it with its own black frame insertion. A vendor that strobes the
// backlight itself declares ro.gammaos.bfi.backend=vendor: the same switch then starts the
// vendor's strobe (its init triggers on persist.gammaos.bfi.enable), and SurfaceFlinger must not
// insert black frames on top of it, so every SurfaceFlinger check of the switch goes through here.
inline bool gammaosSfBfiEnabled() {
    static const bool vendorOwns =
            base::GetProperty("ro.gammaos.bfi.backend", "") == "vendor";
    return !vendorOwns && base::GetBoolProperty("persist.gammaos.bfi.enable", false);
}

} // namespace android
