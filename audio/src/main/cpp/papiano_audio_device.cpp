#include "papiano_audio_device.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <new>

#ifdef PAPIANO_AUDIO_DEVICE_TEST
#include "tests/audio_device_fake_aaudio.h"
#elif defined(__ANDROID__)
#include <aaudio/AAudio.h>
#endif

namespace papiano {
#if defined(__ANDROID__) || defined(PAPIANO_AUDIO_DEVICE_TEST)
namespace {
constexpr int64_t kMs = 1'000'000;
constexpr int64_t kIdleNs = 100 * kMs;
constexpr int64_t kStallNs = 1'500 * kMs;
constexpr int64_t kStableNs = 2'000 * kMs;
constexpr int kMaxRecoveryAttempts = 3;
int64_t nowNs() {
#ifdef PAPIANO_AUDIO_DEVICE_TEST
    return driver::timeNs;
#else
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
        std::chrono::steady_clock::now().time_since_epoch()).count();
#endif
}
static_assert(std::atomic<int64_t>::is_always_lock_free);
static_assert(std::atomic<int32_t>::is_always_lock_free);
static_assert(std::atomic<bool>::is_always_lock_free);
} // namespace

struct AudioDevice::Impl {
    Render render;
    void* context;
    const int rate;
    std::atomic<int64_t> cursor;
    std::atomic<int32_t> failure{0};
    std::atomic<bool> closing{false};

    // Below this line all data belongs to the control thread, never the callback.
    AAudioStream* stream = nullptr;
    DeviceStats snapshot;
    bool wanted = false, terminal = false, started = false;
    int retries = 0;
    int32_t lastXruns = -1, lastRecoveryError = 0;
    int64_t totalXruns = 0;
    int64_t idleSince = 0, retryAfter = 0, startedAt = 0, lastProgress = 0;
    int64_t lastTimestampPoll = 0, lastBufferTune = 0;

    Impl(int hz, void* target, Render fn, int64_t frame)
        : render(fn), context(target), rate(hz), cursor(frame) {
        snapshot.submitted = snapshot.presented = snapshot.epochBase = frame;
        idleSince = nowNs();
    }

    static aaudio_data_callback_result_t data(AAudioStream*, void* user, void* pcm, int32_t n) {
        auto& d = *static_cast<Impl*>(user);
        if (n <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;
        if (d.closing.load(std::memory_order_acquire)) {
            std::memset(pcm, 0, static_cast<size_t>(n) * 2 * sizeof(int16_t));
            return AAUDIO_CALLBACK_RESULT_STOP;
        }
        // No JNI, stream control, heap traffic, locks or I/O on the realtime path.
        d.render(d.context, static_cast<int16_t*>(pcm), n);
        d.cursor.fetch_add(n, std::memory_order_release);
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    static void error(AAudioStream*, void* user, aaudio_result_t code) {
        static_cast<Impl*>(user)->failure.store(code, std::memory_order_release);
    }

    bool open(aaudio_sharing_mode_t mode) {
        AAudioStreamBuilder* builder = nullptr;
        auto result = AAudio_createStreamBuilder(&builder);
        if (result != AAUDIO_OK) { snapshot.error = result; return false; }
        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        AAudioStreamBuilder_setSharingMode(builder, mode);
        AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_GAME);
        AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
        AAudioStreamBuilder_setChannelCount(builder, 2);
        // The existing synth and scheduled MIDI times are in this clock. Never silently
        // switch rates on a route change, which would change pitch and desync visuals.
        AAudioStreamBuilder_setSampleRate(builder, rate);
        AAudioStreamBuilder_setDataCallback(builder, data, this);
        AAudioStreamBuilder_setErrorCallback(builder, error, this);
        closing.store(false, std::memory_order_release);
        failure.store(0, std::memory_order_release);
        result = AAudioStreamBuilder_openStream(builder, &stream);
        AAudioStreamBuilder_delete(builder);
        if (result != AAUDIO_OK) { stream = nullptr; snapshot.error = result; return false; }
        if (AAudioStream_getFormat(stream) != AAUDIO_FORMAT_PCM_I16 ||
            AAudioStream_getChannelCount(stream) != 2 ||
            AAudioStream_getSampleRate(stream) != rate) {
            snapshot.error = AAUDIO_ERROR_INVALID_FORMAT;
            close();
            return false;
        }
        snapshot.sampleRate = AAudioStream_getSampleRate(stream);
        snapshot.burst = AAudioStream_getFramesPerBurst(stream);
        if (snapshot.burst > 0 && snapshot.burst <= rate / 2)
            AAudioStream_setBufferSizeInFrames(stream, 2 * snapshot.burst);
        snapshot.bufferSize = AAudioStream_getBufferSizeInFrames(stream);
        if (snapshot.bufferSize <= 0 || snapshot.burst <= 0 ||
            snapshot.bufferSize > rate || snapshot.burst > rate) {
            snapshot.error = AAUDIO_ERROR_OUT_OF_RANGE;
            close();
            return false;
        }
        snapshot.error = lastRecoveryError;
        snapshot.xruns = -1;
        lastXruns = -1;
        return true;
    }

    bool open() {
        return open(AAUDIO_SHARING_MODE_EXCLUSIVE) || open(AAUDIO_SHARING_MODE_SHARED);
    }

    void close() {
        if (!stream) return;
        closing.store(true, std::memory_order_release);
        if (started) AAudioStream_requestStop(stream);
        // AAudio allows closing callback-driven streams from the non-callback owner.
        // close() retires the callback thread. No new stream shares this state until
        // it returns; in particular, a final in-flight render is included in cursor.
        AAudioStream_close(stream);
        stream = nullptr;
        started = snapshot.running = false;
        snapshot.submitted = cursor.load(std::memory_order_acquire);
        snapshot.presented = snapshot.submitted;
        snapshot.head = -1;
        snapshot.timestampNs = 0;
        snapshot.timestampValid = false;
    }

    void recover(int32_t code, int64_t now) {
        close();
        lastRecoveryError = snapshot.error = code;
        // Disconnections are notified on the callback, never reopened there. Give
        // the audio service time to settle; no sleep in either callback or poll().
        if (++retries > kMaxRecoveryAttempts) { terminal = true; return; }
        retryAfter = now + (20 * kMs << (retries - 1));
    }

    void observe(int64_t now) {
        const int64_t rendered = cursor.load(std::memory_order_acquire);
        if (rendered != snapshot.submitted) {
            lastProgress = now;
            if (now - startedAt >= kStableNs) retries = 0;
        } else if (now - lastProgress >= kStallNs) {
            recover(AAUDIO_ERROR_TIMEOUT, now);
            return;
        }
        snapshot.submitted = rendered;
        const int64_t relative = rendered - snapshot.epochBase;
        const auto read = AAudioStream_getFramesRead(stream);
        snapshot.head = read >= 0 && read <= relative ? snapshot.epochBase + read : -1;
        if (now - lastTimestampPoll >= 20 * kMs) {
            lastTimestampPoll = now;
            int64_t pos = 0, time = 0;
            snapshot.timestampValid =
                AAudioStream_getTimestamp(stream, CLOCK_MONOTONIC, &pos, &time) == AAUDIO_OK &&
                pos >= 0 && pos <= relative && time > 0 && time <= now &&
                now - time <= 500 * kMs;
            snapshot.timestampNs = snapshot.timestampValid ? time : 0;
            if (snapshot.timestampValid) snapshot.presented = snapshot.epochBase + pos;
        }
        if (!snapshot.timestampValid) {
            snapshot.presented = snapshot.head >= 0 ? snapshot.head :
                std::max(snapshot.epochBase, rendered - snapshot.bufferSize);
        }
        const int32_t xruns = AAudioStream_getXRunCount(stream);
        if (xruns < 0) {
            // Preserve the count and previous successful reading internally. Exposing
            // the old value here would report zero glitches while the driver is blind.
            snapshot.xruns = -1;
            return;
        }
        // Rebase a reset within one stream without inventing new xruns. New streams
        // start with lastXruns == -1 so their startup glitches still enter the total.
        const int32_t delta = std::max(0, xruns - std::max(0, lastXruns));
        totalXruns += delta;
        snapshot.xruns = totalXruns;
        lastXruns = xruns;
        // Ignore startup transients for tuning, but not in telemetry. Increase only
        // on a fresh xrun; no shrinking/oscillation during the same stream epoch.
        if (delta > 0 && now - startedAt >= 250 * kMs && now - lastBufferTune >= 100 * kMs) {
            const int32_t cap = AAudioStream_getBufferCapacityInFrames(stream);
            const int32_t desired = std::min(cap, snapshot.bufferSize + snapshot.burst);
            if (desired > snapshot.bufferSize) {
                const int32_t applied = AAudioStream_setBufferSizeInFrames(stream, desired);
                if (applied > 0) snapshot.bufferSize = applied;
            }
            lastBufferTune = now;
        }
    }

    void service() {
        if (terminal) return;
        const int64_t now = nowNs();
        if (!wanted) {
            // Leave enough time for the very last mixed buffer, including DSP tails,
            // to reach the sink. Release even an idle exclusive route for other apps.
            const int64_t drain = (int64_t(snapshot.bufferSize) + snapshot.burst) *
                1'000'000'000LL / rate;
            if (now - idleSince >= std::max(kIdleNs, drain)) {
                close();
                retries = 0;
                retryAfter = 0;
                return;
            }
        }
        if (!stream) {
            if (!wanted || now < retryAfter) return;
            if (!open()) { recover(snapshot.error, now); return; }
        }
        int32_t code = failure.load(std::memory_order_acquire);
        const auto state = AAudioStream_getState(stream);
        if (!code && state == AAUDIO_STREAM_STATE_DISCONNECTED) code = AAUDIO_ERROR_DISCONNECTED;
        if (code) { recover(code, now); return; }
        if (!started) {
            if (!wanted) return;
            snapshot.epochBase = snapshot.submitted = snapshot.presented =
                cursor.load(std::memory_order_acquire);
            const auto result = AAudioStream_requestStart(stream);
            if (result != AAUDIO_OK) { recover(result, now); return; }
            ++snapshot.epoch;
            started = snapshot.running = true;
            startedAt = lastProgress = now;
            lastTimestampPoll = 0;
        }
        observe(now);
    }
};

bool AudioDevice::start(int rate, void* ctx, Render render, int64_t first) {
    if (impl_ || !ctx || !render || rate < 8000 || rate > 192000 || first < 0) return false;
    impl_ = new (std::nothrow) Impl(rate, ctx, render, first);
    if (impl_ && impl_->open()) return true;
    stop();
    return false;
}
void AudioDevice::setActive(bool active) {
    if (!impl_ || impl_->wanted == active) return;
    impl_->wanted = active;
    if (!active) impl_->idleSince = nowNs();
}
DeviceStats AudioDevice::stats() {
    if (!impl_) return {};
    impl_->service();
    return impl_->snapshot;
}
bool AudioDevice::failed() const { return !impl_ || impl_->terminal; }
void AudioDevice::stop() {
    if (impl_) { impl_->close(); delete impl_; impl_ = nullptr; }
}
#else
// JVM host runs must exercise the platform fallback, not pretend to own an Android device.
bool AudioDevice::start(int, void*, Render, int64_t) { return false; }
void AudioDevice::setActive(bool) {}
DeviceStats AudioDevice::stats() { return {}; }
bool AudioDevice::failed() const { return true; }
void AudioDevice::stop() {}
#endif
AudioDevice::~AudioDevice() { stop(); }
} // namespace papiano
