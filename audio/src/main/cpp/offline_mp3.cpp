#include "offline_mp3.h"
#include <algorithm>
#include <unistd.h>
namespace minidaw {
std::unique_ptr<OfflineMp3> OfflineMp3::open(const char* bank,const char* output) {
    std::unique_ptr<OfflineMp3> self(new OfflineMp3);
    self->bank_ = Sf2Engine::load(bank, Rate);
    if (!self->bank_) return nullptr;
    shine_config_t cfg{};
    shine_set_config_mpeg_defaults(&cfg.mpeg);
    cfg.wave.channels = PCM_STEREO;
    cfg.wave.samplerate = Rate;
    cfg.mpeg.mode = STEREO;
    cfg.mpeg.bitr = 192; // 576 full bytes per MPEG-1 layer III frame; no fractional-byte flush.
    self->enc_.reset(shine_initialise(&cfg));
    if (!self->enc_ || shine_samples_per_pass(self->enc_.get()) != 1152) return nullptr;
    self->out_.reset(std::fopen(output,"wb"));
    if (!self->out_) return nullptr;
    return self;
}
bool OfflineMp3::encode() noexcept {
    int n = 0;
    auto* bytes = shine_encode_buffer_interleaved(enc_.get(),pcm_.data(),&n);
    used_ = 0;
    return bytes && n==576 && std::fwrite(bytes,1,n,out_.get())==static_cast<size_t>(n);
}
bool OfflineMp3::advance(int frames) noexcept {
    while (frames>0) {
        const int n = std::min(frames,1152-used_);
        bank_->render(pcm_.data()+2*used_,n);
        frames-=n; used_+=n;
        if (used_==1152 && !encode()) return false;
    }
    return true;
}
bool OfflineMp3::finish() noexcept {
    if (used_) {
        std::fill(pcm_.begin()+2*used_,pcm_.end(),0);
        if(!encode()) return false;
    }
    // Drain the encoder analysis window with silence, without truncating the final note.
    pcm_.fill(0);
    if (!encode()) return false;
    int n=0;
    auto* bytes = shine_flush(enc_.get(),&n);
    if(n<0 || (n && (!bytes || std::fwrite(bytes,1,n,out_.get())!=static_cast<size_t>(n)))) return false;
    return !std::ferror(out_.get()) && !std::fflush(out_.get()) && !::fsync(::fileno(out_.get()));
}
}
