#include "offline_audio.h"
#include <algorithm>
#include <bit>
#include <unistd.h>
namespace minidaw {
std::unique_ptr<OfflineAudio> OfflineAudio::open(const char* bank,const char* output,bool wave) {
    std::unique_ptr<OfflineAudio> self(new OfflineAudio);
    self->bank_ = Sf2Engine::load(bank, Rate);
    if (!self->bank_) return nullptr;
    self->out_.reset(std::fopen(output,"wb"));
    if (!self->out_) return nullptr;
    self->wave_=wave;
    if (wave) {
        if (!self->writeWaveHeader()) return nullptr;
        return self;
    }
    shine_config_t cfg{};
    shine_set_config_mpeg_defaults(&cfg.mpeg);
    cfg.wave.channels = PCM_STEREO;
    cfg.wave.samplerate = Rate;
    cfg.mpeg.mode = STEREO;
    cfg.mpeg.bitr = 192; // 576 full bytes per MPEG-1 layer III frame; no fractional-byte flush.
    self->enc_.reset(shine_initialise(&cfg));
    if (!self->enc_ || shine_samples_per_pass(self->enc_.get()) != 1152) return nullptr;
    return self;
}
bool OfflineAudio::encode() noexcept {
    int n = 0;
    auto* bytes = shine_encode_buffer_interleaved(enc_.get(),pcm_.data(),&n);
    used_ = 0;
    return bytes && n==576 && std::fwrite(bytes,1,n,out_.get())==static_cast<size_t>(n);
}
// Canonical 44-byte RIFF/WAVE, PCM signed 16-bit little endian. We write only
// to a private seekable staging file; the SAF provider later receives a sequential copy.
bool OfflineAudio::writeWaveHeader() noexcept {
    std::array<unsigned char,44> h{};
    auto tag=[&](size_t pos,const char* s){std::copy_n(s,4,h.begin()+pos);};
    auto le=[&](size_t pos,uint32_t x,unsigned count){for(unsigned i=0;i<count;++i)h[pos+i]=static_cast<unsigned char>(x>>(8*i));};
    if(waveBytes_>MaxWaveBytes) return false;
    tag(0,"RIFF"); le(4,36+static_cast<uint32_t>(waveBytes_),4); tag(8,"WAVE");
    tag(12,"fmt "); le(16,16,4); le(20,1,2); le(22,2,2);
    le(24,Rate,4); le(28,Rate*4,4); le(32,4,2); le(34,16,2);
    tag(36,"data"); le(40,static_cast<uint32_t>(waveBytes_),4);
    return std::fseek(out_.get(),0,SEEK_SET)==0 && std::fwrite(h.data(),1,h.size(),out_.get())==h.size();
}
bool OfflineAudio::flushFrames() noexcept {
    if(!wave_) return encode();
    static_assert(std::endian::native==std::endian::little,"Android PCM bytes must be little endian");
    const size_t bytes=static_cast<size_t>(used_)*4;
    if(bytes>MaxWaveBytes-waveBytes_ || std::fwrite(pcm_.data(),1,bytes,out_.get())!=bytes) return false;
    waveBytes_+=bytes; used_=0;
    return true;
}
bool OfflineAudio::advance(int frames) noexcept {
    while (frames>0) {
        const int n = std::min(frames,1152-used_);
        bank_->render(pcm_.data()+2*used_,n);
        frames-=n; used_+=n;
        if (used_==1152 && !flushFrames()) return false;
    }
    return true;
}
bool OfflineAudio::finish() noexcept {
    if(wave_){
        // No MPEG frame padding or encoder-delay silence in the PCM container.
        if(!flushFrames() || !waveBytes_ || !writeWaveHeader()) return false;
        return !std::ferror(out_.get()) && !std::fflush(out_.get()) && !::fsync(::fileno(out_.get()));
    }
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
