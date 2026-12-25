#include "sf2_engine.h"
#include "papiano_audio_device.h"
#include <jni.h>
#include <array>
#include <memory>
#include <new>

namespace {
struct Engine {
    explicit Engine(std::unique_ptr<minidaw::Sf2Engine> s): synth(std::move(s)) {}
    std::unique_ptr<minidaw::Sf2Engine> synth;
    papiano::AudioDevice device;
};
Engine* instance(jlong p) noexcept { return reinterpret_cast<Engine*>(p); }
void render(void* ctx,int16_t* pcm,int frames) {
    static_cast<Engine*>(ctx)->synth->render(pcm,frames);
}
}
#define JNI_AUDIO(name) Java_game_papiano_midieditor_audio_NativeAudio_##name
extern "C" {
JNIEXPORT jlong JNICALL JNI_AUDIO(create)(JNIEnv* env,jobject,jstring path,jint rate) {
    if(!path) return 0;
    const char* filename=env->GetStringUTFChars(path,nullptr);
    if(!filename) return 0;
    auto synth=minidaw::Sf2Engine::load(filename,rate);
    env->ReleaseStringUTFChars(path,filename);
    if(!synth) return 0;
    try { return reinterpret_cast<jlong>(new Engine(std::move(synth))); }
    catch(...) { return 0; }
}
JNIEXPORT void JNICALL JNI_AUDIO(destroy)(JNIEnv*,jobject,jlong ptr) {
    delete instance(ptr); // device destructor quiesces callback before synth destruction.
}
JNIEXPORT jboolean JNICALL JNI_AUDIO(startDevice)(JNIEnv*,jobject,jlong ptr) {
    auto* e=instance(ptr);
    if(!e) return false;
    if(!e->device.start(e->synth->sampleRate(),e,render)) return false;
    e->device.setActive(true);
    e->device.stats();
    return !e->device.failed();
}
JNIEXPORT void JNICALL JNI_AUDIO(stopDevice)(JNIEnv*,jobject,jlong ptr) {
    auto* e=instance(ptr);
    if(e) e->device.stop();
}
JNIEXPORT jboolean JNICALL JNI_AUDIO(serviceDevice)(JNIEnv*,jobject,jlong ptr) {
    auto* e=instance(ptr);
    if(!e) return false;
    e->device.stats();
    return !e->device.failed();
}
JNIEXPORT void JNICALL JNI_AUDIO(resetStopped)(JNIEnv*,jobject,jlong ptr) {
    if(auto* e=instance(ptr)) e->synth->resetStopped();
}
JNIEXPORT jboolean JNICALL JNI_AUDIO(send)(JNIEnv*,jobject,jlong ptr,jint status,jint d1,jint d2) {
    auto* e=instance(ptr);
    if(!e || d1<0 || d1>127 || d2<0 || d2>127 ||
        (status!=0x100 && status!=0x101 && status!=0x102 && (status<0x80 || status>0xEF))) return false;
    return e->synth->enqueue({status,d1,d2});
}
JNIEXPORT jboolean JNICALL JNI_AUDIO(sendBatch)(JNIEnv* env,jobject,jlong ptr,jintArray packed,jint from,jint count) {
    auto* e=instance(ptr);
    if(!e || !packed || from<0 || count<0 || from>env->GetArrayLength(packed)-count)return false;
    // Copy small slices; do not pin/copy the full immutable song array for each deadline.
    std::array<jint,256> raw;
    std::array<minidaw::Message,256> batch;
    while(count>0){
        const jint n=count>256?256:count;
        env->GetIntArrayRegion(packed,from,n,raw.data());
        if(env->ExceptionCheck())return false;
        for(jint i=0;i<n;++i){
            const auto value=static_cast<unsigned>(raw[i]);
            const int status=value&255,d1=(value>>8)&255,d2=(value>>16)&255;
            if(status<0x80 || status>0xEF || d1>127 || d2>127 || (value>>24)!=0)return false;
            batch[i]={status,d1,d2};
        }
        if(!e->synth->enqueueBatch(batch.data(),n))return false;
        from+=n;count-=n;
    }
    return true;
}
JNIEXPORT jboolean JNICALL JNI_AUDIO(hasPreset)(JNIEnv*,jobject,jlong ptr,jint bank,jint program) {
    auto* e=instance(ptr);
    return e && bank>=0 && bank<16384 && program>=0 && program<128 && e->synth->hasPreset(bank,program);
}
JNIEXPORT jint JNICALL JNI_AUDIO(presetCount)(JNIEnv*,jobject,jlong ptr) {
    auto* e=instance(ptr);
    return e?e->synth->presetCount():0;
}
// AudioTrack fallback only. The AAudio device is stopped before using this path.
JNIEXPORT void JNICALL JNI_AUDIO(renderPcm)(JNIEnv* env,jobject,jlong ptr,jshortArray output,jint frames) {
    auto* e=instance(ptr);
    if(!e || !output || frames<=0 || frames>2048 || env->GetArrayLength(output)<2*frames) return;
    std::array<int16_t,4096> pcm;
    e->synth->render(pcm.data(),frames);
    env->SetShortArrayRegion(output,0,frames*2,pcm.data());
}
}
