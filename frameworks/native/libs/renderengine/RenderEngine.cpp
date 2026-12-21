/*
 * Copyright 2013 The Android Open Source Project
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

#include <renderengine/RenderEngine.h>

#include <cutils/properties.h>
#include <log/log.h>
#include "renderengine/ExternalTexture.h"
#include "threaded/RenderEngineThreaded.h"

#include "skia/SkiaGLRenderEngine.h"
#include "skia/SkiaVkRenderEngine.h"

namespace android {
namespace renderengine {

std::unique_ptr<RenderEngine> RenderEngine::create(const RenderEngineCreationArgs& args) {
    if (args.threaded == Threaded::YES) {
        switch (args.graphicsApi) {
            case GraphicsApi::GL:
                ALOGD("Threaded RenderEngine with SkiaGL Backend");
                return renderengine::threaded::RenderEngineThreaded::create([args]() {
                    return android::renderengine::skia::SkiaGLRenderEngine::create(args);
                });
            case GraphicsApi::VK:
                ALOGD("Threaded RenderEngine with SkiaVK Backend");
                return renderengine::threaded::RenderEngineThreaded::create([args]() {
                    return android::renderengine::skia::SkiaVkRenderEngine::create(args);
                });
        }
    }

    switch (args.graphicsApi) {
        case GraphicsApi::GL:
            ALOGD("RenderEngine with SkiaGL Backend");
            return renderengine::skia::SkiaGLRenderEngine::create(args);
        case GraphicsApi::VK:
            ALOGD("RenderEngine with SkiaVK Backend");
            return renderengine::skia::SkiaVkRenderEngine::create(args);
    }
}

RenderEngine::~RenderEngine() = default;

void RenderEngine::validateInputBufferUsage(const sp<GraphicBuffer>& buffer) {
    LOG_ALWAYS_FATAL_IF(!(buffer->getUsage() & GraphicBuffer::USAGE_HW_TEXTURE),
                        "input buffer not gpu readable");
}

void RenderEngine::validateOutputBufferUsage(const sp<GraphicBuffer>& buffer) {
    LOG_ALWAYS_FATAL_IF(!(buffer->getUsage() & GraphicBuffer::USAGE_HW_RENDER),
                        "output buffer not gpu writeable");
}

ftl::Future<FenceResult> RenderEngine::drawLayers(const DisplaySettings& display,
                                                  const std::vector<LayerSettings>& layers,
                                                  const std::shared_ptr<ExternalTexture>& buffer,
                                                  base::unique_fd&& bufferFence) {
    const auto resultPromise = std::make_shared<std::promise<FenceResult>>();
    std::future<FenceResult> resultFuture = resultPromise->get_future();
    updateProtectedContext(layers, buffer);
    drawLayersInternal(std::move(resultPromise), display, layers, buffer, std::move(bufferFence));
    return resultFuture;
}

ftl::Future<FenceResult> RenderEngine::drawOverdrive(
        const OverdriveSettings& settings, const std::shared_ptr<ExternalTexture>& current,
        base::unique_fd&& currentFence, const std::shared_ptr<ExternalTexture>& previous,
        const std::shared_ptr<ExternalTexture>& output, base::unique_fd&& outputFence) {
    const auto resultPromise = std::make_shared<std::promise<FenceResult>>();
    std::future<FenceResult> resultFuture = resultPromise->get_future();
    drawOverdriveInternal(std::move(resultPromise), settings, current, std::move(currentFence),
                          previous, output, std::move(outputFence));
    return resultFuture;
}

void RenderEngine::drawOverdriveInternal(
        const std::shared_ptr<std::promise<FenceResult>>&& resultPromise,
        const OverdriveSettings&, const std::shared_ptr<ExternalTexture>&, base::unique_fd&&,
        const std::shared_ptr<ExternalTexture>&, const std::shared_ptr<ExternalTexture>&,
        base::unique_fd&&) {
    resultPromise->set_value(base::unexpected(INVALID_OPERATION));
}

void RenderEngine::updateProtectedContext(const std::vector<LayerSettings>& layers,
                                          const std::shared_ptr<ExternalTexture>& buffer) {
    const bool needsProtectedContext =
            (buffer && (buffer->getUsage() & GRALLOC_USAGE_PROTECTED)) ||
            std::any_of(layers.begin(), layers.end(), [](const LayerSettings& layer) {
                const std::shared_ptr<ExternalTexture>& buffer = layer.source.buffer.buffer;
                return buffer && (buffer->getUsage() & GRALLOC_USAGE_PROTECTED);
            });
    useProtectedContext(needsProtectedContext);
}

} // namespace renderengine
} // namespace android
