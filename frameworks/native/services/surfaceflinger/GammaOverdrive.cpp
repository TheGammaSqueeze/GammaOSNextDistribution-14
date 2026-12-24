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

#define ATRACE_TAG ATRACE_TAG_GRAPHICS
#undef LOG_TAG
#define LOG_TAG "GammaOverdrive"

#include "GammaOverdrive.h"

#include <android-base/properties.h>
#include <android-base/strings.h>
#include <android-base/unique_fd.h>
#include <cutils/trace.h>
#include <log/log.h>
#include <renderengine/impl/ExternalTexture.h>
#include <ui/GraphicBuffer.h>
#include <utils/Timers.h>
#include <utils/Trace.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "FrontEnd/LayerSnapshot.h"
#include "LayerFE.h"

namespace android {

using aidl::android::hardware::graphics::composer3::Composition;

namespace {

constexpr const char* kConfPath = "/vendor/etc/gammaos/overdrive.conf";
constexpr int64_t kPollIntervalNs = 500'000'000;   // switch and strength re-read twice a second
constexpr int64_t kForgetAfterFrames = 3;           // state of a layer not composed for this long

int parsePanels(const std::string& v);   // below, with the other property readers

base::unique_fd dupFence(const sp<Fence>& fence) {
    if (!fence || !fence->isValid()) return {};
    return base::unique_fd(fence->dup());
}

bool correctableFormat(int32_t format) {
    // 8 bits per channel RGB: the table is in 8-bit code values
    return format == PIXEL_FORMAT_RGBA_8888 || format == PIXEL_FORMAT_RGBX_8888 ||
            format == PIXEL_FORMAT_BGRA_8888;
}

std::shared_ptr<renderengine::ExternalTexture> makeTexture(renderengine::RenderEngine& re,
                                                           uint32_t w, uint32_t h, int32_t format,
                                                           const char* name, uint64_t extraUsage = 0) {
    const uint64_t usage = GRALLOC_USAGE_HW_RENDER | GRALLOC_USAGE_HW_TEXTURE |
            GRALLOC_USAGE_HW_COMPOSER | extraUsage;
    sp<GraphicBuffer> buffer = sp<GraphicBuffer>::make(w, h, static_cast<PixelFormat>(format), 1u, usage,
                                                         std::string(name));
    if (buffer->initCheck() != NO_ERROR) {
        ALOGW("could not allocate a %ux%u buffer (format %d)", w, h, format);
        return nullptr;
    }
    return std::make_shared<renderengine::impl::ExternalTexture>(
            buffer, re,
            renderengine::impl::ExternalTexture::Usage::READABLE |
                    renderengine::impl::ExternalTexture::Usage::WRITEABLE);
}

} // namespace

void GammaOverdrive::loadConfig() {
    mConfigLoaded = true;
    mProfiles.clear();
    FILE* f = fopen(kConfPath, "re");
    if (!f) return;
    char line[1024];
    Profile cur;
    bool open = false;
    while (fgets(line, sizeof(line), f)) {
        std::string s(line);
        if (const size_t hash = s.find('#'); hash != std::string::npos) s.resize(hash);
        s = base::Trim(s);
        if (s.empty()) continue;
        if (!open && base::StartsWith(s, "panels") && s.find('=') != std::string::npos) {
            mConfPanels = parsePanels(base::Trim(s.substr(s.find('=') + 1)));
            continue;
        }
        if (s[0] == '[') {
            if (open) mProfiles.push_back(cur);
            cur = Profile();
            open = true;
            const size_t close = s.find(']');
            const std::string body =
                    s.substr(1, close == std::string::npos ? std::string::npos : close - 1);
            bool first = true;
            for (const std::string& word : base::Split(body, " \t")) {
                if (word.empty()) continue;
                if (first && word == "panel") {
                    first = false;
                    continue;
                }
                first = false;
                cur.matches.push_back(word);
            }
            continue;
        }
        if (!open) continue;
        const size_t eq = s.find('=');
        if (eq == std::string::npos) continue;
        const std::string key = base::Trim(s.substr(0, eq));
        if (key == "role") {
            cur.role = base::Trim(s.substr(eq + 1)) == "bottom" ? 2 : 1;
            continue;
        }
        const float v = strtof(base::Trim(s.substr(eq + 1)).c_str(), nullptr);
        Knobs& k = cur.knobs;
        if (key == "kuphi") k.kuphi = v;
        else if (key == "kuplo") k.kuplo = v;
        else if (key == "gam") k.gam = v;
        else if (key == "kdn") k.kdn = v;
        else if (key == "thr") k.thr = v;
        else if (key == "capup") k.capUp = v;
        else if (key == "capdn") k.capDown = v;
        else if (key == "head") k.headHigh = k.headLow = v;
        else if (key == "headhi") k.headHigh = v;
        else if (key == "headlo") k.headLow = v;
        else if (key == "updst") k.upDst = v;
        else if (key == "dndst") k.downDst = v;
        else if (key == "min_area") cur.minArea = v;
        else if (key == "strobe") cur.strobe = v;
    }
    if (open) mProfiles.push_back(cur);
    fclose(f);
    ALOGI("%zu panel profile(s) in %s", mProfiles.size(), kConfPath);
}

const GammaOverdrive::Profile* GammaOverdrive::findProfile(const DisplayInfo& display) const {
    const std::string port = display.port ? "port=" + std::to_string(*display.port) : "";
    const std::string modeA =
            "mode=" + std::to_string(display.width) + "x" + std::to_string(display.height);
    const std::string modeB =
            "mode=" + std::to_string(display.height) + "x" + std::to_string(display.width);
    const Profile* byMode = nullptr;
    const Profile* fallback = nullptr;
    for (const Profile& p : mProfiles) {
        for (const std::string& m : p.matches) {
            if (!port.empty() && m == port) return &p;   // the port is the most specific key
            if (!byMode && (m == modeA || m == modeB)) byMode = &p;
            if (!fallback && m == "default") fallback = &p;
        }
    }
    return byMode ? byMode : fallback;
}

namespace {

// "top", "bottom", "both", "none" as a mask of roles; -1 for anything else.
int parsePanels(const std::string& v) {
    if (v == "top") return 1;
    if (v == "bottom") return 2;
    if (v == "both") return 3;
    if (v == "none") return 0;
    return -1;
}

// "gray:LEVEL[,m]", "rgb,RRGGBB[,m]" (also after "gray:"), "0" or empty: off. A trailing
// ";boxes=RRGGBB,RRGGBB,RRGGBB,RRGGBB" gives the four boxes those colours, top to bottom, and
// drops their outline (gray boxes on a gray field: the gray to gray steps).
bool parsePattern(std::string v, bool* moving, float* colour, float (*box)[3], bool* outline) {
    v = base::Trim(v);
    if (v.empty() || v == "0" || v == "off") return false;
    const size_t bx = v.find(";boxes=");
    if (bx != std::string::npos) {
        const char* q = v.c_str() + bx + 7;
        for (int i = 0; i < 4; i++) {
            char* end = nullptr;
            const unsigned long c = strtoul(q, &end, 16);
            if (end == q) return false;
            box[i][0] = ((c >> 16) & 0xff) / 255.0f;
            box[i][1] = ((c >> 8) & 0xff) / 255.0f;
            box[i][2] = (c & 0xff) / 255.0f;
            q = *end == ',' ? end + 1 : end;
        }
        *outline = false;
        v.resize(bx);
    }
    *moving = base::EndsWith(v, ",m");
    if (*moving) v.resize(v.size() - 2);
    if (base::StartsWith(v, "gray:")) v = v.substr(5);
    if (base::StartsWith(v, "rgb,") || base::StartsWith(v, "rgb:")) {
        const unsigned long c = strtoul(v.c_str() + 4, nullptr, 16);
        colour[0] = ((c >> 16) & 0xff) / 255.0f;
        colour[1] = ((c >> 8) & 0xff) / 255.0f;
        colour[2] = (c & 0xff) / 255.0f;
        return true;
    }
    char* end = nullptr;
    const long level = strtol(v.c_str(), &end, 10);
    if (end == v.c_str()) return false;
    colour[0] = colour[1] = colour[2] = std::clamp(level, 0L, 255L) / 255.0f;
    return true;
}

} // namespace

void GammaOverdrive::pollSettings() {
    const int64_t now = systemTime(SYSTEM_TIME_MONOTONIC);
    if (mLastPollNs != 0 && now - mLastPollNs < kPollIntervalNs) return;
    mLastPollNs = now;
    if (!mConfigLoaded) loadConfig();
    std::string on = base::GetProperty("persist.gammaos.overdrive.enable", "");
    if (on.empty()) on = base::GetProperty("ro.gammaos.overdrive.default", "0");
    const bool enabled = atoi(on.c_str()) != 0 && !mProfiles.empty();
    const int pct = std::clamp(base::GetIntProperty("persist.gammaos.overdrive.strength", 100), 0,
                               200);
    mStrength = pct / 100.0f;
    // The panels whose backlight strobes (the vendor's BFI): a profile's "strobe =" scales its
    // gains there. Under a strobe the eye sees the panel only while it is lit, so arriving early
    // counts for more than what follows the flash.
    int strobing = 0;
    const std::string bfi = base::GetProperty("persist.gammaos.bfi.enable", "");
    const bool vendorBfi = base::GetProperty("ro.gammaos.bfi.backend", "") == "vendor";
    if (vendorBfi && (bfi == "true" || bfi == "1")) {
        strobing = parsePanels(base::GetProperty("persist.gammaos.bfi.panels", ""));
        if (strobing < 0) strobing = 3;
    }
    if (strobing != mStrobePanels) ALOGI("backlight strobe on panels mask %d", strobing);
    mStrobePanels = strobing;

    int panels = parsePanels(base::GetProperty("persist.gammaos.overdrive.panels", ""));
    if (panels < 0) panels = parsePanels(base::GetProperty("ro.gammaos.overdrive.panels", ""));
    if (panels < 0) panels = mConfPanels;
    if (panels < 0) panels = 1;
    if (panels != mPanels) {
        ALOGI("panels %s", panels == 0 ? "none" : panels == 1 ? "top" : panels == 2 ? "bottom" : "both");
    }
    mPanels = panels;

    // Tracking: the test property first, then the setting.
    std::string trackText = base::GetProperty("sys.gammaos.overdrive.track", "");
    if (trackText.empty()) trackText = base::GetProperty("persist.gammaos.overdrive.track", "");
    float track = trackText.empty() ? 0.0f : strtof(trackText.c_str(), nullptr);
    if (!(track > 0.0f) || track > 4.0f) track = 0.0f;
    if (track != mTrack) {
        if (track > 0.0f) ALOGI("tracking on (trust %g)", track);
        else ALOGI("tracking off");
    }
    mTrack = track;

    // Live knobs: KUPHI,KUPLO,GAM,KDN,THR,CAPUP,CAPDN[,HEADHI[,HEADLO[,UPDST,DNDST]]] (one
    // headroom number alone is both ends)
    const std::string od = base::GetProperty("sys.gammaos.overdrive.od", "");
    Knobs k;
    float n[11] = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
    const int got = od.empty() ? 0
            : sscanf(od.c_str(), "%f,%f,%f,%f,%f,%f,%f,%f,%f,%f,%f", &n[0], &n[1], &n[2], &n[3],
                     &n[4], &n[5], &n[6], &n[7], &n[8], &n[9], &n[10]);
    const bool override = got >= 7;
    if (override) {
        k.kuphi = n[0]; k.kuplo = n[1]; k.gam = n[2]; k.kdn = n[3];
        k.thr = n[4]; k.capUp = n[5]; k.capDown = n[6];
        k.headHigh = got >= 8 ? n[7] : 0;
        k.headLow = got >= 9 ? n[8] : k.headHigh;
        k.upDst = got >= 10 ? n[9] : 0;
        k.downDst = got >= 11 ? n[10] : 0;
    }
    if (override != mOverride || (override && memcmp(&k, &mOverrideKnobs, sizeof(k)) != 0)) {
        if (override) {
            ALOGI("live knobs %g,%g,%g,%g,%g,%g,%g,%g,%g,%g,%g", k.kuphi, k.kuplo, k.gam, k.kdn,
                  k.thr, k.capUp, k.capDown, k.headHigh, k.headLow, k.upDst, k.downDst);
        } else {
            ALOGI("live knobs cleared, the vendor profiles again");
        }
    }
    mOverride = override;
    if (override) mOverrideKnobs = k;

    Pattern pat;
    pat.on = !mProfiles.empty() &&
            parsePattern(base::GetProperty("sys.gammaos.overdrive.pattern", ""), &pat.moving,
                         pat.colour, pat.box, &pat.outline);
    const bool patChanged = pat.on != mPattern.on || pat.moving != mPattern.moving ||
            memcmp(pat.colour, mPattern.colour, sizeof(pat.colour)) != 0 ||
            memcmp(pat.box, mPattern.box, sizeof(pat.box)) != 0;
    if (patChanged) {
        if (pat.on) {
            ALOGI("test pattern on (field %.0f,%.0f,%.0f%s)", pat.colour[0] * 255,
                  pat.colour[1] * 255, pat.colour[2] * 255, pat.moving ? ", four moving boxes" : "");
        } else {
            ALOGI("test pattern off");
        }
    }
    if (enabled != mEnabled) ALOGI("overdrive %s", enabled ? "on" : "off");
    if (enabled != mEnabled || pat.on != mPattern.on) {
        // what the layers last showed is not what comes next: no history across the change
        for (auto& [_, st] : mLayers) st.previousValid = false;
    }
    mEnabled = enabled;
    mPattern = pat;
    mActive = (mEnabled || mPattern.on) && mPanels != 0;
}

bool GammaOverdrive::update() {
    pollSettings();
    if (!mActive && (!mLayers.empty() || !mSwaps.empty())) dropAll();
    return mActive;
}

renderengine::OverdriveSettings GammaOverdrive::settingsFor(const Profile& profile, uint32_t width,
                                                            uint32_t height, bool turned) const {
    // The KPA's units into the pass's: gains in sixteenths to fractions (the strength on them),
    // 5-bit levels to 0..1 (x8 in 8-bit code values).
    const Knobs& k = mOverride ? mOverrideKnobs : profile.knobs;
    renderengine::OverdriveSettings s;
    float strength = mStrength;
    if (!mOverride && (mStrobePanels & profile.role) != 0 && profile.strobe > 0.0f) {
        strength *= profile.strobe / 100.0f;
    }
    s.kuphi = k.kuphi / 16.0f * strength;
    s.kuplo = k.kuplo / 16.0f * strength;
    s.kdn = k.kdn / 16.0f * strength;
    s.blend = (k.gam - 16.0f) / 16.0f;
    s.threshold = k.thr * 8.0f / 255.0f;
    s.capUp = k.capUp * 8.0f / 255.0f;
    s.capDown = k.capDown * 8.0f / 255.0f;
    s.targetUp = k.upDst / 16.0f;
    s.targetDown = k.downDst / 16.0f;
    if (mEnabled) {
        // Both ends together never take more than half the range, whatever the numbers say.
        float hi = std::max(0.0f, k.headHigh * 8.0f / 255.0f);
        float lo = std::max(0.0f, k.headLow * 8.0f / 255.0f);
        const float both = hi + lo;
        if (both > 0.5f) {
            hi *= 0.5f / both;
            lo *= 0.5f / both;
        }
        s.headLow = lo;
        s.span = 1.0f - lo - hi;
    }
    if (mPattern.on) {
        // four boxes stacked in the screen's height, sweeping across it once every 1.5 s: in a
        // buffer turned on its way to the screen, the layout runs along the transposed axes
        s.pattern = true;
        s.patternSwap = turned;
        if (turned) std::swap(width, height);
        s.patternMoving = mPattern.moving;
        std::copy(std::begin(mPattern.colour), std::end(mPattern.colour), s.patternColor);
        memcpy(s.patternBox, mPattern.box, sizeof(s.patternBox));
        s.patternOutline = mPattern.outline;
        int side = std::min<int>((int)height / 6, (int)width / 4);
        side = std::max(side, 3);
        const int gap = std::max(0, ((int)height - 4 * side) / 5);
        const int travel = (int)width - side - 2 * gap;
        const int64_t ms = systemTime(SYSTEM_TIME_MONOTONIC) / 1000000;
        const float ph = (float)(ms % 1500) / 1500.0f;
        const float tri = ph < 0.5f ? ph * 2.0f : 2.0f - ph * 2.0f;
        s.patternSide = (float)side;
        s.patternGap = (float)gap;
        s.patternLeft = (float)(gap + (travel > 0 ? (int)std::lround(tri * (float)travel) : 0));
    }
    return s;
}

void GammaOverdrive::dropAll() {
    mLayers.clear();
    mSwaps.clear();
    mScheduleFollowUp = false;
}

void GammaOverdrive::prepare(renderengine::RenderEngine& re,
                             const std::vector<DisplayInfo>& displays,
                             const std::vector<LayerFE*>& layers,
                             std::vector<std::pair<ui::LayerFilter, Region>>* invalidate) {
    if (!mActive) return;
    ATRACE_CALL();
    mFrame++;

    for (LayerFE* fe : layers) {
        auto* snap = fe ? fe->mSnapshot.get() : nullptr;
        if (!snap || !snap->externalTexture || snap->hasProtectedContent) continue;
        if (snap->compositionType != Composition::DEVICE &&
            snap->compositionType != Composition::CLIENT) {
            continue;
        }
        const DisplayInfo* display = nullptr;
        for (const DisplayInfo& d : displays) {
            if (d.layerStack == snap->outputFilter.layerStack) {
                display = &d;
                break;
            }
        }
        if (!display || display->width <= 0 || display->height <= 0) continue;
        const Profile* profile = findProfile(*display);
        // (a panel not chosen: no pass and no state; what a layer had there is forgotten)
        if (!profile || (mPanels & profile->role) == 0) continue;
        const sp<GraphicBuffer>& buffer = snap->externalTexture->getBuffer();
        if (!buffer || !correctableFormat(buffer->getPixelFormat())) continue;
        const FloatRect& b = snap->transformedBounds;
        const float area = std::max(0.0f, b.getWidth()) * std::max(0.0f, b.getHeight());
        if (area < profile->minArea * (float)display->width * (float)display->height) continue;

        LayerState& st = mLayers[snap->uniqueSequence];
        st.lastSeenFrame = mFrame;
        st.layerStack = snap->outputFilter.layerStack;
        if (st.width != buffer->getWidth() || st.height != buffer->getHeight() ||
            st.format != buffer->getPixelFormat()) {
            st = LayerState();   // new size or format: start over (old buffers go with it)
            st.width = buffer->getWidth();
            st.height = buffer->getHeight();
            st.format = buffer->getPixelFormat();
            st.lastSeenFrame = mFrame;
            st.layerStack = snap->outputFilter.layerStack;
        }
        const int lastShown = st.shownSlot;
        st.shownSlot = -1;   // the app's own buffer, unless corrected below

        // (the test pattern is drawn anew at every composition: it moves)
        const bool newBuffer = mPattern.on || snap->frameNumber != st.lastFrameNumber ||
                buffer->getId() != st.lastBufferId;
        if (!newBuffer) {
            if (st.followUpOwed) {
                // The follow-up: the same picture uncorrected. The buffer change is enough for
                // HWC; client composition also needs the area marked dirty.
                st.followUpOwed = false;
                st.landingValid = false;   // (tracking: the panel is taken to have arrived)
                const Rect r(static_cast<int32_t>(std::floor(b.left)),
                             static_cast<int32_t>(std::floor(b.top)),
                             static_cast<int32_t>(std::ceil(b.right)),
                             static_cast<int32_t>(std::ceil(b.bottom)));
                if (invalidate) invalidate->emplace_back(snap->outputFilter, Region(r));
            }
            (void)lastShown;
            continue;
        }
        st.lastFrameNumber = snap->frameNumber;
        st.lastBufferId = buffer->getId();
        st.followUpOwed = false;

        if (!st.previous) {
            st.previous = makeTexture(re, st.width, st.height, PIXEL_FORMAT_RGBA_8888,
                                      "GammaOverdrivePrevious");
            if (!st.previous) continue;
        }
        // Turned: the buffer's own transform and the layer's, combined, include a quarter turn
        // (layer stack space is what the viewer sees upright).
        const bool turned = ((snap->geomBufferTransform ^ snap->geomLayerTransform.getOrientation()) &
                             ui::Transform::ROT_90) != 0;
        renderengine::OverdriveSettings settings = settingsFor(*profile, st.width, st.height, turned);
        settings.correct = mEnabled && st.previousValid;

        // A free pool slot: never the one on screen, nor one whose release is not known yet.
        int slot = -1;
        // (with the pattern on the layer always shows the pass's output: the pattern itself)
        if (st.previousValid || mPattern.on) {
            for (int i = 0; i < kPoolSize; i++) {
                const int k = (lastShown + 1 + i + kPoolSize) % kPoolSize;
                if (st.pool[k].shown) continue;
                if (!st.pool[k].texture) {
                    // The app buffer's own usage too: the composer takes a buffer it can scan
                    // (e.g. a rotated layer needs the compressed layout the app's buffer has);
                    // without it the layer fell back to client composition.
                    // Always RGBA: the render engine reads every correctable format but can draw
                    // only into RGBA (BGRA has no hardware buffer format of its own and is bound
                    // read only, RGBX is not renderable in Skia). The pass writes the layer's
                    // colours with alpha 1 for an opaque one, so the composer shows the same.
                    st.pool[k].texture = makeTexture(re, st.width, st.height, PIXEL_FORMAT_RGBA_8888,
                                                     "GammaOverdriveOut",
                                                     buffer->getUsage() &
                                                             ~(uint64_t)(GRALLOC_USAGE_SW_READ_MASK |
                                                                         GRALLOC_USAGE_SW_WRITE_MASK |
                                                                         GRALLOC_USAGE_PROTECTED));
                    if (!st.pool[k].texture) continue;
                }
                slot = k;
                break;
            }
        }

        if (slot < 0) {
            // First frame of the layer (or no free slot): only keep the history. The app's
            // buffer goes out as it is; the copy is ordered before the next pass on the GPU.
            re.drawOverdrive(settings, snap->externalTexture, dupFence(snap->acquireFence),
                             st.previous, nullptr, {});
            st.previousValid = true;
            st.landingValid = false;
            continue;
        }

        // Tracking: this frame corrected from the landings of the frame before when it followed
        // at once, and its own landings kept for the next (the other buffer of the two).
        const bool track = mTrack > 0.0f && settings.correct;
        const int landingNext = st.landingNow ^ 1;
        if (track) {
            for (auto& l : st.landing) {
                if (!l) {
                    l = makeTexture(re, st.width, st.height, PIXEL_FORMAT_RGBA_8888,
                                    "GammaOverdriveLanding");
                }
            }
        }
        const bool trackable = track && st.landing[0] && st.landing[1];
        if (trackable) {
            settings.track = mTrack;
            settings.landingIn = st.landingValid ? st.landing[st.landingNow] : nullptr;
            settings.landingOut = st.landing[landingNext];
        }

        OutSlot& out = st.pool[slot];
        auto result = re.drawOverdrive(settings, snap->externalTexture,
                                       dupFence(snap->acquireFence), st.previous, out.texture,
                                       dupFence(out.releaseFence))
                              .get();
        if (!result.ok()) {
            ALOGW("overdrive pass failed (%d), layer goes out uncorrected", result.error());
            st.previousValid = false;
            st.landingValid = false;
            continue;
        }
        if (trackable) st.landingNow = landingNext;
        st.landingValid = trackable;
        mSwaps.push_back({fe, snap->externalTexture, snap->buffer, snap->acquireFence});
        snap->externalTexture = out.texture;
        snap->buffer = out.texture->getBuffer();
        snap->acquireFence = result.value();
        out.shown = true;
        out.releaseFence = nullptr;
        st.shownSlot = slot;
        st.previousValid = true;
        // A corrected frame owes the next refresh its follow-up; the moving pattern needs every
        // refresh (client composition also needs the area marked dirty).
        st.followUpOwed = settings.correct;
        if (settings.correct || (mPattern.on && mPattern.moving)) mScheduleFollowUp = true;
        if (mPattern.on && invalidate) {
            const Rect r(static_cast<int32_t>(std::floor(b.left)),
                         static_cast<int32_t>(std::floor(b.top)),
                         static_cast<int32_t>(std::ceil(b.right)),
                         static_cast<int32_t>(std::ceil(b.bottom)));
            invalidate->emplace_back(snap->outputFilter, Region(r));
        }
    }
}

bool GammaOverdrive::finish(const std::function<sp<Fence>(ui::LayerStack)>& presentFence) {
    // The frontend gets its snapshots back exactly as it built them.
    for (Swap& s : mSwaps) {
        auto* snap = s.layerFE->mSnapshot.get();
        if (!snap) continue;
        snap->externalTexture = std::move(s.texture);
        snap->buffer = std::move(s.buffer);
        snap->acquireFence = std::move(s.acquireFence);
    }
    mSwaps.clear();
    if (mLayers.empty()) return false;

    for (auto it = mLayers.begin(); it != mLayers.end();) {
        LayerState& st = it->second;
        if (mFrame - st.lastSeenFrame >= kForgetAfterFrames) {
            it = mLayers.erase(it);
            continue;
        }
        // A slot that left the screen is free once the frame that replaced it is on the glass.
        sp<Fence> fence;
        for (int i = 0; i < kPoolSize; i++) {
            OutSlot& out = st.pool[i];
            if (!out.shown || i == st.shownSlot) continue;
            if (!fence) fence = presentFence(st.layerStack);
            if (fence && fence->isValid()) {
                out.releaseFence = fence;
                out.shown = false;
            }
        }
        ++it;
    }
    const bool followUp = mScheduleFollowUp;
    mScheduleFollowUp = false;
    return followUp;
}

} // namespace android
