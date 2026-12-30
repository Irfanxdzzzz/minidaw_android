#pragma once
#include <atomic>
#include <array>
#include <cstdint>
#include <memory>

struct tsf;

namespace minidaw {
struct Message { int status, data1, data2; };
class Sf2Engine {
public:
    static std::unique_ptr<Sf2Engine> load(const char* file, int rate);
    ~Sf2Engine();
    Sf2Engine(const Sf2Engine&) = delete;
    Sf2Engine& operator=(const Sf2Engine&) = delete;
    bool enqueue(Message message) noexcept;
    bool enqueueBatch(const Message* messages,unsigned count) noexcept;
    void render(int16_t* interleaved, int frames) noexcept;
    // Only when output is completely stopped.
    void resetStopped() noexcept;
    bool hasPreset(int bank, int program) const noexcept;
    int presetCount() const noexcept;
    // Exclusive non-realtime render instance only; never use for the live audio device.
    void offlineMessage(Message message) noexcept { apply(message); }
    bool hasVoices() const noexcept;
    int sampleRate() const noexcept { return rate_; }
private:
    explicit Sf2Engine(tsf* font, int rate) noexcept;
    void apply(Message message) noexcept;
    void reset() noexcept;
    void selectProgram(int channel, int program) noexcept;
    static constexpr unsigned Capacity = 16384; 
    tsf* font_;
    int rate_;
    std::array<Message, Capacity> messages_{};
    std::atomic<unsigned> read_{0}, write_{0};
    std::atomic<bool> overflow_{false};
    std::array<int, 16> bankMsb_{}, bankLsb_{};
    std::array<bool, 17> playable_{};
};
} // namespace minidaw
