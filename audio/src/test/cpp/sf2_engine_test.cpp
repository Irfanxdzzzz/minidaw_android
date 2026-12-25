#include "sf2_engine.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <chrono>
#include <array>
#include <vector>
using minidaw::Sf2Engine;

static std::vector<int16_t> render(Sf2Engine& e,int frames) {
    std::vector<int16_t> pcm(frames*2);
    e.render(pcm.data(),frames);
    return pcm;
}
static double rms(const std::vector<int16_t>& pcm,int side=-1) {
    double sum=0; size_t n=0;
    for(size_t i=0;i<pcm.size();++i)
        if(side==-1 || int(i%2)==side) { sum+=double(pcm[i])*pcm[i]; ++n; }
    return std::sqrt(sum/n);
}
static void clean(Sf2Engine& e) {
    e.enqueue({0x100,0,0}); render(e,8192);
}
int main(int argc,char** argv) {
    assert(argc==2);
    auto e=Sf2Engine::load(argv[1],48000);
    assert(e && e->presetCount()>=128 && e->hasPreset(0,0) &&
           e->hasPreset(0,41) && e->hasPreset(128,0));
    assert(rms(render(*e,4096))==0);
    // Same isolated key and velocity, different GM sample program.
    e->enqueue({0x90,60,100});
    auto piano=render(*e,4096);
    assert(rms(piano)>20);
    clean(*e);
    e->enqueue({0xC1,41,0});
    e->enqueue({0x91,60,100});
    auto viola=render(*e,4096);
    assert(rms(viola)>20 && piano!=viola);
    clean(*e);
    // Velocity affects the audible sample playback.
    e->enqueue({0x90,60,30});
    auto soft=rms(render(*e,4096));
    clean(*e);
    e->enqueue({0x90,60,120});
    auto loud=rms(render(*e,4096));
    assert(loud>soft*1.5);
    clean(*e);
    // Same pitch on distinct channels, release one channel only. Pedal on ch 1.
    e->enqueue({0xC1,41,0});
    e->enqueue({0xB1,64,127});
    e->enqueue({0x90,60,100});
    e->enqueue({0x91,60,100});
    render(*e,8192);
    e->enqueue({0x80,60,0});
    e->enqueue({0x81,60,0});
    auto held=rms(render(*e,48000));
    assert(held>10);
    e->enqueue({0xB1,64,0});
    render(*e,96000);
    assert(rms(render(*e,8192))<5);
    clean(*e);
    // A separate channel remains active while the other is silenced.
    e->enqueue({0xC0,41,0});
    e->enqueue({0xC1,41,0});
    e->enqueue({0x90,60,100});
    e->enqueue({0x91,64,100});
    auto both=rms(render(*e,24000));
    e->enqueue({0xB0,120,0});
    auto single=rms(render(*e,24000));
    assert(both>10 && single>10);
    e->enqueue({0xB1,7,0});
    assert(rms(render(*e,4096))<5);
    clean(*e);
    // Explicit pan control affects separate stereo output levels.
    e->enqueue({0xB0,10,0});
    e->enqueue({0x90,60,100});
    auto left=render(*e,8192);
    assert(rms(left,0)>rms(left,1)*1.5);
    clean(*e);
    e->enqueue({0xB0,10,127});
    e->enqueue({0x90,60,100});
    auto right=render(*e,8192);
    assert(rms(right,1)>rms(right,0)*1.5);
    clean(*e);
    e->enqueue({0x101,1,0});
    assert(rms(render(*e,4096))>5);
    clean(*e);
    // Same-deadline batches must be bit-identical to individual ordered messages.
    auto batched=Sf2Engine::load(argv[1],48000);
    auto individual=Sf2Engine::load(argv[1],48000);
    assert(batched && individual);
    const minidaw::Message setup[]={{0xC1,41,0},{0xB1,7,99},{0xB1,10,80},{0xB1,64,127},
        {0x90,55,80},{0x91,60,90},{0x81,60,0}};
    assert(batched->enqueueBatch(setup,sizeof(setup)/sizeof(setup[0])));
    for(auto m:setup)assert(individual->enqueue(m));
    assert(render(*batched,8192)==render(*individual,8192));
    // Queue overflow must panic safely, not leave a stuck note/pedal.
    std::vector<minidaw::Message> oversized(16385,{0xB1,64,127});
    assert(!batched->enqueueBatch(oversized.data(),oversized.size()));
    render(*batched,8192);
    assert(rms(render(*batched,8192))<5);
    // Host throughput audit, not a phone latency/FPS claim. Reuse PCM memory exactly as callback.
    auto measure=[&](int blocks){
        std::array<int16_t,512> pcm;
        auto start=std::chrono::steady_clock::now();
        for(int i=0;i<blocks;++i)e->render(pcm.data(),256);
        return std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
    };
    const auto idleMs=measure(2000);
    std::vector<minidaw::Message> poly;
    for(int ch=0;ch<8;++ch){
        poly.push_back({0xC0|ch,41,0});
        for(int key=36;key<44;++key)poly.push_back({0x90|ch,key+ch*2,50+ch*8});
    }
    assert(e->enqueueBatch(poly.data(),poly.size()));
    const auto denseMs=measure(1000);
    clean(*e);
    std::printf("Host native render: 2000 idle 256-frame blocks %.2fms, 1000 64-note-polyphony blocks %.2fms (5333ms realtime budget); ordered batch + overflow safety passed.\n",idleMs,denseMs);
    // Malformed/unavailable fonts fail without pretending there is sound.
    assert(!Sf2Engine::load("/nonexistent-file",48000));
    std::printf("SF2: %d presets, RMS piano %.1f viola %.1f, velocity %.1f -> %.1f, sustain %.1f; channel isolation, CC7/10/64 and click passed.\n",
        e->presetCount(),rms(piano),rms(viola),soft,loud,held);
}
