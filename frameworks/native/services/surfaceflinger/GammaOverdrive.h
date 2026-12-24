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

// GammaOS LCD overdrive for SurfaceFlinger.
//
// Slow LCD panels trail moving edges because a pixel covers only part of a step in one refresh.
// The fix corrects every new frame against the previous one so the pixel lands in time, with the
// KPA rule (renderengine::OverdriveSettings; knobs per panel in the vendor file, in the KPA's
// units). Here it is applied per LAYER, not per display: composition is never switched to the
// GPU for it, HWC overlays stay as they are.
//
//  - A layer qualifies when it shows an 8-bit RGB buffer, covers at least `min_area` of a display
//    whose panel has a block in the vendor file (/vendor/etc/gammaos/overdrive.conf) and is one of
//    the panels chosen (persist.gammaos.overdrive.panels = top | bottom | both | none, falling back
//    to ro.gammaos.overdrive.panels, the file's "panels =" line, then top; a block's "role ="
//    says which panel it is), and is not protected. A display not chosen gets nothing. That is the game or video surface; bars and small overlays never qualify.
//  - When such a layer latched a new buffer, the GPU writes a corrected copy into a buffer of a
//    small pool owned by the layer's state, and that copy replaces the layer's buffer in this
//    composition only (HWC or RenderEngine, whichever SurfaceFlinger chose). The pass waits on
//    the app's acquire fence on the GPU and its own fence becomes the acquire fence, so the
//    frame leaves in the same refresh.
//  - A layer without a new buffer gets no pass: a still screen costs nothing. After a corrected
//    frame exactly one more composition is scheduled, in which the layer shows its own
//    (uncorrected) buffer, so the last picture on the panel is never an over-driven one.
//  - The previous frame is a copy of the app's uncorrected buffer, kept per layer and dropped
//    with the layer or when it stops qualifying.
//  - Tracking (persist.gammaos.overdrive.track = 1, sys.gammaos.overdrive.track for a test):
//    a frame that follows a corrected one at once is corrected from where the panel has got to
//    by the rule's own account, not from the previous picture, so a step the rule had to cut
//    short goes on being driven by the frames that follow.
//
// Live, not persisted: sys.gammaos.overdrive.od =
// KUPHI,KUPLO,GAM,KDN,THR,CAPUP,CAPDN[,HEADHI[,HEADLO[,UPDST,DNDST]]]
// overrides every panel's knobs until cleared; sys.gammaos.overdrive.pattern (gray:128,m,
// gray:128, rgb,RRGGBB[,m], 0) puts the four box motion test in place of the qualifying layer's
// content, ahead of the correction, so the pattern is corrected exactly as the app's frames are
// (also with the overdrive off: the baseline). The moving pattern recomposes every refresh.
//
// Off (no vendor file, or persist.gammaos.overdrive.enable / ro.gammaos.overdrive.default 0, and
// no pattern): one clock read per composition, nothing else.

#include <cstdint>
#include <functional>
#include <memory>
#include <optional>
#include <string>
#include <unordered_map>
#include <vector>

#include <renderengine/ExternalTexture.h>
#include <renderengine/RenderEngine.h>
#include <ui/DisplayId.h>
#include <ui/Fence.h>
#include <ui/LayerStack.h>
#include <ui/Region.h>
#include <utils/StrongPointer.h>

namespace android {

class LayerFE;

class GammaOverdrive {
public:
    struct DisplayInfo {
        ui::LayerStack layerStack;
        std::optional<uint8_t> port;   // physical display port (none for virtual displays)
        int32_t width = 0;
        int32_t height = 0;
    };

    // Once per composition, first: re-reads the switch now and then and returns whether the
    // feature is on (nothing else needs to run when it is not).
    bool update();

    // Before CompositionEngine::present, with the frame's layers. Swaps corrected buffers into
    // the qualifying snapshots and adds to `invalidate` the areas that must be recomposed for a
    // follow-up frame (layer filter, region).
    void prepare(renderengine::RenderEngine& re, const std::vector<DisplayInfo>& displays,
                 const std::vector<LayerFE*>& layers,
                 std::vector<std::pair<ui::LayerFilter, Region>>* invalidate);

    // Right after CompositionEngine::present, before the snapshots go back to the frontend:
    // puts the app's own buffers back. `presentFence` gives the present fence of the display
    // showing a layer stack. Returns whether one more composition must be scheduled.
    bool finish(const std::function<sp<Fence>(ui::LayerStack)>& presentFence);

private:
    // The KPA knobs in its units (gains in sixteenths, levels in 5-bit steps).
    struct Knobs {
        float kuphi = 8, kuplo = 2, gam = 22, kdn = 6, thr = 2, capUp = 3, capDown = 2;
        float headHigh = 0, headLow = 0;   // room kept free above white and below black
        float upDst = 0, downDst = 0;      // sixteenths of the gain lost at a white target
    };
    struct Profile {
        std::vector<std::string> matches;
        Knobs knobs;
        float minArea = 0.25f;
        int role = 1;                // 1 top, 2 bottom
        float strobe = 100;          // percent on the gains while this panel's backlight strobes
    };
    struct Pattern {
        bool on = false, moving = false;
        float colour[3] = {0.5f, 0.5f, 0.5f};
        float box[4][3] = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}, {1, 1, 0}};
        bool outline = true;
    };

    static constexpr int kPoolSize = 4;

    struct OutSlot {
        std::shared_ptr<renderengine::ExternalTexture> texture;
        sp<Fence> releaseFence;     // signals once the display no longer reads it
        bool shown = false;         // on screen, or replaced but release fence not known yet
    };

    struct LayerState {
        uint32_t width = 0, height = 0;
        int32_t format = 0;
        std::shared_ptr<renderengine::ExternalTexture> previous;
        bool previousValid = false;
        // Tracking: where the panel's pixels are after the last corrected frame by the rule's
        // own account (renderengine::OverdriveSettings), two buffers written in turn. Valid
        // from one new frame to the next; a follow-up (the picture as it is) ends it, the panel
        // is taken to have arrived then.
        std::shared_ptr<renderengine::ExternalTexture> landing[2];
        int landingNow = 0;
        bool landingValid = false;
        OutSlot pool[kPoolSize];
        int shownSlot = -1;          // pool slot composed in the last frame, -1 = app buffer
        int replacedSlot = -1;       // slot that left the screen this frame, needs its fence
        uint64_t lastFrameNumber = 0;
        uint64_t lastBufferId = 0;
        bool followUpOwed = false;   // last composition showed a corrected buffer
        int64_t lastSeenFrame = 0;
        ui::LayerStack layerStack;
    };

    struct Swap {
        LayerFE* layerFE;
        std::shared_ptr<renderengine::ExternalTexture> texture;
        sp<GraphicBuffer> buffer;
        sp<Fence> acquireFence;
    };

    void pollSettings();
    void loadConfig();
    const Profile* findProfile(const DisplayInfo& display) const;
    void dropAll();
    // turned: the buffer reaches the screen turned 90 or 270 degrees (the pattern is transposed)
    renderengine::OverdriveSettings settingsFor(const Profile& profile, uint32_t width,
                                                uint32_t height, bool turned = false) const;

    std::vector<Profile> mProfiles;
    bool mConfigLoaded = false;
    bool mEnabled = false;          // the overdrive itself
    bool mActive = false;           // the overdrive or the test pattern
    float mStrength = 1.0f;
    int mStrobePanels = 0;          // the roles whose backlight strobes now (the vendor's BFI)
    int mConfPanels = -1;           // the vendor file's "panels =" line
    int mPanels = 1;                // the roles corrected now
    float mTrack = 0.0f;            // tracking: 0 off, else the trust in the rule's account (1)
    bool mOverride = false;         // sys.gammaos.overdrive.od
    Knobs mOverrideKnobs;
    Pattern mPattern;
    int64_t mLastPollNs = 0;
    int64_t mFrame = 0;
    std::unordered_map<uint32_t, LayerState> mLayers;   // by snapshot unique sequence
    std::vector<Swap> mSwaps;                            // this frame's replaced buffers
    std::vector<uint32_t> mComposedThisFrame;            // layers seen this frame
    bool mScheduleFollowUp = false;
};

} // namespace android
