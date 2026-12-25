#include "sf2_engine.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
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
    // Malformed/unavailable fonts fail without pretending there is sound.
    assert(!Sf2Engine::load("/nonexistent-file",48000));
    std::printf("SF2: %d presets, RMS piano %.1f viola %.1f, velocity %.1f -> %.1f, sustain %.1f; channel isolation, CC7/10/64 and click passed.\n",
        e->presetCount(),rms(piano),rms(viola),soft,loud,held);
}
