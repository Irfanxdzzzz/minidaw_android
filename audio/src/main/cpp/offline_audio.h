#pragma once
#include "sf2_engine.h"
#include <cstdio>
#include <array>
extern "C" {
#include "shine/layer3.h"
}
namespace minidaw {
// Single owner, no hardware output, capture, song-sized PCM buffer or temporary WAV.
class OfflineAudio {
    std::unique_ptr<Sf2Engine> bank_;
    std::unique_ptr<shine_global_flags, decltype(&shine_close)> enc_{nullptr,shine_close};
    std::unique_ptr<FILE,decltype(&std::fclose)> out_{nullptr,std::fclose};
    std::array<int16_t,2304> pcm_{};
    static constexpr uint64_t MaxWaveBytes = (uint64_t{UINT32_MAX} - 36) & ~uint64_t{3};
    uint64_t waveBytes_ = 0;
    bool wave_ = false;
    bool writeWaveHeader() noexcept;
    bool flushFrames() noexcept;
    int used_ = 0;
    bool encode() noexcept;
    OfflineAudio() = default;
public:
    static constexpr int Rate = 48000;
    static std::unique_ptr<OfflineAudio> open(const char* bank,const char* output,bool wave);
    bool advance(int frames) noexcept;
    void send(Message msg) noexcept { bank_->offlineMessage(msg); }
    bool active() const noexcept { return bank_->hasVoices(); }
    bool finish() noexcept;
};
}
