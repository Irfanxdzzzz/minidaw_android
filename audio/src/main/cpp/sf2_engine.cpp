#include "sf2_engine.h"
#define TSF_IMPLEMENTATION
#include "tsf.h"

#include <algorithm>
#include <array>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>

namespace minidaw {
namespace {
constexpr size_t MaxFontBytes = 128 * 1024 * 1024;
// Bank files are copied into app-private storage before loading. Validate and decode
// through the same open regular file: replacing its pathname cannot swap the input.
// Only a small page of validation data is retained alongside TSF's actual sample buffer.
class FontSource {
    std::unique_ptr<FILE, int(*)(FILE*)> file_{nullptr,std::fclose};
    struct stat initial_{};
    mutable std::array<unsigned char,16384> page_{};
    mutable size_t pageAt_=0, pageSize_=0;
    size_t cursor_=0;
    bool failed_=false;
    static bool sameTime(timespec a,timespec b) {
        return a.tv_sec==b.tv_sec && a.tv_nsec==b.tv_nsec;
    }
public:
    explicit FontSource(const char* path) {
        const int fd=::open(path,O_RDONLY|O_CLOEXEC|O_NONBLOCK);
        if(fd<0) throw std::runtime_error("Cannot open SoundFont");
        file_.reset(::fdopen(fd,"rb"));
        if(!file_) { ::close(fd); throw std::runtime_error("Cannot read SoundFont"); }
        if(::fstat(fd,&initial_)!=0 || !S_ISREG(initial_.st_mode) ||
           initial_.st_size<=0 || static_cast<uint64_t>(initial_.st_size)>MaxFontBytes)
            throw std::runtime_error("Invalid SoundFont file");
    }
    size_t size() const { return static_cast<size_t>(initial_.st_size); }
    unsigned char operator[](size_t offset) const {
        if(offset>=size()) throw std::runtime_error("Invalid SoundFont offset");
        if(offset<pageAt_ || offset-pageAt_>=pageSize_) {
            pageAt_=offset-offset%page_.size();
            pageSize_=std::min(page_.size(),size()-pageAt_);
            if(std::fseek(file_.get(),static_cast<long>(pageAt_),SEEK_SET)!=0 ||
               std::fread(page_.data(),1,pageSize_,file_.get())!=pageSize_)
                throw std::runtime_error("Incomplete SoundFont");
        }
        return page_[offset-pageAt_];
    }
    bool unchanged() const {
        struct stat now{};
        return ::fstat(::fileno(file_.get()),&now)==0 && initial_.st_size==now.st_size &&
               sameTime(initial_.st_mtim,now.st_mtim) && sameTime(initial_.st_ctim,now.st_ctim);
    }
    bool rewindForDecode() {
        return unchanged() && std::fseek(file_.get(),0,SEEK_SET)==0;
    }
    bool complete() const { return !failed_ && cursor_==size() && unchanged(); }
    static int read(void* source,void* dst,unsigned count) {
        auto& s=*static_cast<FontSource*>(source);
        // The TSF callback convention is all-or-nothing; never return a partial header.
        if(!s.failed_ && count<=s.size()-s.cursor_ &&
           std::fread(dst,1,count,s.file_.get())==count) {
            s.cursor_+=count;
            return static_cast<int>(count);
        }
        s.failed_=true;
        std::memset(dst,0,count);
        return 0;
    }
    static int skip(void* source,unsigned count) {
        auto& s=*static_cast<FontSource*>(source);
        if(!s.failed_ && count<=s.size()-s.cursor_ &&
           std::fseek(s.file_.get(),static_cast<long>(count),SEEK_CUR)==0) {
            s.cursor_+=count;
            return 1;
        }
        s.failed_=true;
        return 0;
    }
};
struct Table {
    size_t offset = 0, count = 0, width = 0;
};
bool four(const FontSource& b, size_t at, const char* fourcc) {
    return at <= b.size() && b.size() - at >= 4 && b[at]==fourcc[0] && b[at+1]==fourcc[1] &&
           b[at+2]==fourcc[2] && b[at+3]==fourcc[3];
}
uint32_t little32(const FontSource& b, size_t at) {
    return uint32_t(b[at]) | uint32_t(b[at+1]) << 8 |
           uint32_t(b[at+2]) << 16 | uint32_t(b[at+3]) << 24;
}
uint16_t little16(const FontSource& b, size_t at) {
    return uint16_t(b[at]) | uint16_t(b[at+1]) << 8;
}
// Bound allocations and validate terminal indices before entering the third-party parser.
// Reject compressed SF3 data, ROM samples and malformed/oversized banks instead of fake playback.
bool validate(const FontSource& b, size_t& samples) {
    if (b.size() < 12 || !four(b,0,"RIFF") || !four(b,8,"sfbk") ||
        little32(b,4) != b.size()-8) return false;
    constexpr const char* names[] = {"phdr","pbag","pmod","pgen","inst","ibag","imod","igen","shdr"};
    constexpr size_t widths[] = {38,4,10,4,22,4,10,4,46};
    Table t[9]{};
    bool hasVersion=false;
    samples = 0;
    for (size_t p = 12; p < b.size();) {
        if (b.size()-p < 12 || !four(b,p,"LIST")) return false;
        size_t n=little32(b,p+4), a=p+8;
        if (n<4 || n>b.size()-a || (n&1)) return false;
        bool pdta=four(b,a,"pdta"), sdta=four(b,a,"sdta"), info=four(b,a,"INFO");
        for (size_t q=a+4,e=a+n; q<e;) {
            if (e-q<8) return false;
            size_t len=little32(b,q+4), start=q+8;
            if (len>e-start || (len&1)) return false;
            if(info && four(b,q,"ifil")) {
                if(hasVersion || len!=4 || little16(b,start)!=2) return false;
                hasVersion=true;
            }
            if(sdta && four(b,q,"smpl")) {
                if(samples || len<4) return false;
                samples=len/2;
            }
            if(pdta) for (size_t i=0;i<9;++i) if(four(b,q,names[i])) {
                if(t[i].width || len<widths[i] || len%widths[i]) return false;
                t[i]={start,len/widths[i],widths[i]};
                if(t[i].count>65536) return false;
            }
            q=start+len;
        }
        p=a+n;
    }
    if(!hasVersion || !samples || t[0].count<2 || t[0].count>4096 || t[4].count<2 || t[8].count<2) return false;
    for(const auto& table:t) if(!table.count) return false;
    auto monotone=[&](int source,size_t field,int dest) {
        uint16_t last=0;
        for(size_t i=0;i<t[source].count;++i) {
            uint16_t k=little16(b,t[source].offset+i*t[source].width+field);
            if (k<last || k>=t[dest].count) return false;
            last=k;
        }
        return true;
    };
    if(!monotone(0,24,1) || !monotone(1,0,3) || !monotone(1,2,2) ||
       !monotone(4,20,5) || !monotone(5,0,7) || !monotone(5,2,6)) return false;
    for(size_t i=0;i+1<t[3].count;++i) {
        size_t p=t[3].offset+i*4;
        if(little16(b,p)==41 && little16(b,p+2)>=t[4].count-1) return false;
    }
    for(size_t i=0;i+1<t[7].count;++i) {
        size_t p=t[7].offset+i*4;
        if(little16(b,p)==53 && little16(b,p+2)>=t[8].count-1) return false;
    }
    for(size_t i=0;i+1<t[8].count;++i) {
        size_t p=t[8].offset+i*46;
        uint32_t start=little32(b,p+20),end=little32(b,p+24),loopStart=little32(b,p+28),
            loopEnd=little32(b,p+32),rate=little32(b,p+36);
        uint16_t flags=little16(b,p+44);
        if (start>=end || end>samples || loopStart>loopEnd || loopEnd>samples ||
            rate<4000 || rate>192000 || b[p+40]>127 || (flags&0x8030)) return false;
    }
    return true;
}
} // namespace

std::unique_ptr<Sf2Engine> Sf2Engine::load(const char* file, int rate) {
    if (!file || rate<8000 || rate>192000) return {};
    try {
        FontSource source(file);
        size_t samples=0;
        if(!validate(source,samples) || !source.rewindForDecode()) return {};
        tsf_stream stream{&source,&FontSource::read,&FontSource::skip};
        auto font=std::unique_ptr<tsf,decltype(&tsf_close)>(tsf_load(&stream),tsf_close);
        if(!font || !source.complete() || tsf_get_presetcount(font.get())<1) return {};
        // Guard against generator offsets escaping the sample chunk.
        for(int p=0;p<font->presetNum;++p) {
            auto& preset=font->presets[p];
            for(int i=0;i<preset.regionNum;++i) {
                auto& r=preset.regions[i];
                if(r.offset>=r.end || r.end>=samples || r.loop_start>=samples || r.loop_end>=samples ||
                    !r.sample_rate || r.pitch_keycenter<0 || r.pitch_keycenter>127) return {};
            }
        }
        tsf_set_output(font.get(), TSF_STEREO_INTERLEAVED, rate, -9.0f);
        if(!tsf_set_max_voices(font.get(),256)) return {};
        auto out=std::unique_ptr<Sf2Engine>(new Sf2Engine(font.release(),rate));
        out->reset();
        return out;
    } catch (...) { return {}; }
}

Sf2Engine::Sf2Engine(tsf* font,int rate) noexcept: font_(font), rate_(rate) {}
Sf2Engine::~Sf2Engine() { tsf_close(font_); }
bool Sf2Engine::hasPreset(int bank,int program) const noexcept {
    return tsf_get_presetindex(font_,bank,program)>=0;
}
bool Sf2Engine::hasVoices() const noexcept { return tsf_active_voice_count(font_) > 0; }
int Sf2Engine::presetCount() const noexcept { return tsf_get_presetcount(font_); }
bool Sf2Engine::enqueue(Message m) noexcept {
    unsigned w=write_.load(std::memory_order_relaxed);
    unsigned r=read_.load(std::memory_order_acquire);
    if(w-r>=Capacity) { overflow_.store(true,std::memory_order_release); return false; }
    messages_[w&(Capacity-1)]=m;
    write_.store(w+1,std::memory_order_release);
    return true;
}
bool Sf2Engine::enqueueBatch(const Message* messages,unsigned count) noexcept {
    if(!count)return true;
    if(!messages)return false;
    const unsigned w=write_.load(std::memory_order_relaxed);
    const unsigned r=read_.load(std::memory_order_acquire);
    if(count>Capacity-(w-r)) { overflow_.store(true,std::memory_order_release); return false; }
    for(unsigned i=0;i<count;++i)messages_[(w+i)&(Capacity-1)]=messages[i];
    // A same-deadline group is published as one queue update, preserving MIDI order.
    write_.store(w+count,std::memory_order_release);
    return true;
}
void Sf2Engine::selectProgram(int ch,int program) noexcept {
    const int bank=bankMsb_[ch]*128+bankLsb_[ch];
    // GM channel 10 uses percussion bank 128, and an explicit bank may request
    // a variation in a custom SF2. Fall back only to that same GM program.
    bool found=false;
    if(ch==9) {
        found=tsf_channel_set_bank_preset(font_,ch,128 | bank,program) ||
              tsf_channel_set_bank_preset(font_,ch,128,program) ||
              tsf_channel_set_bank_preset(font_,ch,128,0);
    } else {
        found=tsf_channel_set_bank_preset(font_,ch,bank,program) ||
              (bank!=0 && tsf_channel_set_bank_preset(font_,ch,0,program));
    }
    // A custom piano-only font must not falsely play piano as viola.
    playable_[ch]=found;
}
void Sf2Engine::reset() noexcept {
    for(int ch=0;ch<17;++ch) {
        tsf_channel_sounds_off_all(font_,ch);
        tsf_channel_set_sustain(font_,ch,0);
        tsf_channel_midi_control(font_,ch,121,0);
        tsf_channel_set_pitchwheel(font_,ch,8192);
        tsf_channel_midi_control(font_,ch,7,100);
        tsf_channel_midi_control(font_,ch,10,64);
        if(ch<16) {
            bankMsb_[ch]=bankLsb_[ch]=0;
            selectProgram(ch,0);
        } else {
            playable_[ch]=tsf_channel_set_bank_preset(font_,ch,128,0);
        }
    }
}
void Sf2Engine::resetStopped() noexcept {
    read_.store(write_.load(std::memory_order_relaxed),std::memory_order_relaxed);
    overflow_.store(false,std::memory_order_relaxed);
    reset();
}
void Sf2Engine::apply(Message m) noexcept {
    if(m.status==0x100) { reset(); return; }
    if(m.status==0x102) {
        for(int ch=0;ch<17;++ch) {
            tsf_channel_set_sustain(font_,ch,0);
            tsf_channel_sounds_off_all(font_,ch);
        }
        return;
    }
    if(m.status==0x101) {
        if(playable_[16]) {
            int key=m.data1?76:37;
            tsf_channel_note_off(font_,16,key);
            tsf_channel_note_on(font_,16,key,m.data1?0.8f:0.64f);
        }
        return;
    }
    int command=m.status&0xF0,ch=m.status&0x0F;
    switch(command) {
        case 0x80: tsf_channel_note_off(font_,ch,m.data1); break;
        case 0x90:
            if(m.data2==0) tsf_channel_note_off(font_,ch,m.data1);
            else if(playable_[ch]) tsf_channel_note_on(font_,ch,m.data1,m.data2/127.f);
            break;
        case 0xB0:
            if(m.data1==0) bankMsb_[ch]=m.data2;
            else if(m.data1==32) bankLsb_[ch]=m.data2;
            else {
                if(m.data1==121) {
                    // MIDI Reset All Controllers does not reset channel volume/pan
                    // or the last selected bank/program. Preserve these before TSF's reset.
                    auto& state=font_->channels->channels[ch];
                    const auto volume=state.midiVolume;
                    const auto pan=state.midiPan;
                    tsf_channel_set_sustain(font_,ch,0);
                    tsf_channel_set_pitchwheel(font_,ch,8192);
                    tsf_channel_midi_control(font_,ch,121,0);
                    tsf_channel_midi_control(font_,ch,7,volume>>7);
                    tsf_channel_midi_control(font_,ch,39,volume&127);
                    tsf_channel_midi_control(font_,ch,10,pan>>7);
                    tsf_channel_midi_control(font_,ch,42,pan&127);
                } else if(m.data1>=123 && m.data1<=127) {
                    // All Notes Off/channel mode changes still obey MIDI sustain.
                    const bool sustain=font_->channels->channels[ch].sustain!=0;
                    for(int i=0;i<font_->voiceNum;++i) {
                        auto& voice=font_->voices[i];
                        if(voice.playingPreset!=-1 && voice.playingChannel==ch &&
                            voice.ampenv.segment < TSF_SEGMENT_RELEASE) {
                            if(sustain) voice.heldSustain=1;
                            else tsf_voice_end(font_,&voice);
                        }
                    }
                } else tsf_channel_midi_control(font_,ch,m.data1,m.data2);
            }
            break;
        case 0xC0: selectProgram(ch,m.data1); break;
        case 0xE0: tsf_channel_set_pitchwheel(font_,ch,m.data1 | m.data2<<7); break;
        default: break; // polyphonic/channel pressure not rendered by TSF
    }
}
void Sf2Engine::render(int16_t* output,int frames) noexcept {
    if (overflow_.exchange(false,std::memory_order_acq_rel)) {
        // Dropping note-off on overflow could leave audible voices forever.
        read_.store(write_.load(std::memory_order_acquire),std::memory_order_release);
        reset();
    }
    unsigned r=read_.load(std::memory_order_relaxed);
    auto w=write_.load(std::memory_order_acquire);
    while(r!=w) { apply(messages_[r&(Capacity-1)]); ++r; }
    read_.store(r,std::memory_order_release);
    tsf_render_short(font_,output,frames,0);
}
} // namespace minidaw
