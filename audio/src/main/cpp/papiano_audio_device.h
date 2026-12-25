#pragma once

#include <cstdint>

namespace papiano {

// Frame counters are in the synth's sample clock, not relative to the latest Android stream.
// timestampNs == 0 means presented is only an estimate. Negative head = no driver position.
// xruns is cumulative across route reopens; -1 reports an unavailable read, never a
// zero delta. error is the last stream recovery code, not a health flag: use failed().
struct DeviceStats {
    int64_t submitted = 0, presented = 0, timestampNs = 0, xruns = -1;
    int32_t sampleRate = 0, burst = 0, bufferSize = 0, error = 0;
    int64_t epoch = 0, epochBase = 0, head = -1;
    bool timestampValid = false, running = false;
};

// Only the serialized output owner calls this interface. stats() is the non-realtime
// service pump: poll during playback and idle, and wake immediately when input arrives.
// Never stop or reopen in an Android callback. stop() quiesces the callback before
// the owner is allowed to release the synth or hand it to a different renderer.
class AudioDevice final {
public:
    using Render = void (*)(void*, int16_t* stereo, int frames);
    AudioDevice() = default;
    AudioDevice(const AudioDevice&) = delete;
    AudioDevice& operator=(const AudioDevice&) = delete;
    ~AudioDevice();
    bool start(int sampleRate, void* context, Render render, int64_t firstFrame = 0);
    void setActive(bool active);
    DeviceStats stats();
    bool failed() const;
    void stop();

private:
    struct Impl;
    Impl* impl_ = nullptr;
};

} // namespace papiano
