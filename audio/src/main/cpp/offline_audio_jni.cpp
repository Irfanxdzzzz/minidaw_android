#include "offline_audio.h"
#include <jni.h>
namespace {
using minidaw::OfflineAudio;
OfflineAudio* inst(jlong h){return reinterpret_cast<OfflineAudio*>(h);}
class Utf {
    JNIEnv* env; jstring value;
public:
    const char* ptr;
    Utf(JNIEnv* e,jstring v):env(e),value(v),ptr(e->GetStringUTFChars(v,nullptr)){}
    ~Utf(){if(ptr)env->ReleaseStringUTFChars(value,ptr);}
};
}
#define AUDIO(n) Java_game_papiano_midieditor_audio_NativeAudioRender_##n
extern "C" {
JNIEXPORT jlong JNICALL AUDIO(open)(JNIEnv* e,jobject,jstring bank,jstring target,jboolean wave) {
    if(!bank || !target)return 0;
    Utf b(e,bank);if(!b.ptr)return 0;
    Utf t(e,target);if(!t.ptr)return 0;
    try{return reinterpret_cast<jlong>(OfflineAudio::open(b.ptr,t.ptr,wave==JNI_TRUE).release());}catch(...){return 0;}
}
JNIEXPORT void JNICALL AUDIO(send)(JNIEnv*,jobject,jlong h,jint status,jint a,jint b){
    inst(h)->send({status,a,b});
}
JNIEXPORT jboolean JNICALL AUDIO(render)(JNIEnv*,jobject,jlong h,jint n){
    return n>=0 && n<=16384 && inst(h)->advance(n);
}
JNIEXPORT jboolean JNICALL AUDIO(active)(JNIEnv*,jobject,jlong h){return inst(h)->active();}
JNIEXPORT jboolean JNICALL AUDIO(finish)(JNIEnv*,jobject,jlong h){return inst(h)->finish();}
JNIEXPORT void JNICALL AUDIO(close)(JNIEnv*,jobject,jlong h){delete inst(h);}
}
