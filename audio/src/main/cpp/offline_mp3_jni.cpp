#include "offline_mp3.h"
#include <jni.h>
namespace {
using minidaw::OfflineMp3;
OfflineMp3* inst(jlong h){return reinterpret_cast<OfflineMp3*>(h);}
class Utf {
    JNIEnv* env; jstring value;
public:
    const char* ptr;
    Utf(JNIEnv* e,jstring v):env(e),value(v),ptr(e->GetStringUTFChars(v,nullptr)){}
    ~Utf(){if(ptr)env->ReleaseStringUTFChars(value,ptr);}
};
}
#define MP3(n) Java_game_papiano_midieditor_audio_NativeMp3_##n
extern "C" {
JNIEXPORT jlong JNICALL MP3(open)(JNIEnv* e,jobject,jstring bank,jstring target) {
    if(!bank || !target)return 0;
    Utf b(e,bank);if(!b.ptr)return 0;
    Utf t(e,target);if(!t.ptr)return 0;
    try{return reinterpret_cast<jlong>(OfflineMp3::open(b.ptr,t.ptr).release());}catch(...){return 0;}
}
JNIEXPORT void JNICALL MP3(send)(JNIEnv*,jobject,jlong h,jint status,jint a,jint b){
    inst(h)->send({status,a,b});
}
JNIEXPORT jboolean JNICALL MP3(render)(JNIEnv*,jobject,jlong h,jint n){
    return n>=0 && n<=16384 && inst(h)->advance(n);
}
JNIEXPORT jboolean JNICALL MP3(active)(JNIEnv*,jobject,jlong h){return inst(h)->active();}
JNIEXPORT jboolean JNICALL MP3(finish)(JNIEnv*,jobject,jlong h){return inst(h)->finish();}
JNIEXPORT void JNICALL MP3(close)(JNIEnv*,jobject,jlong h){delete inst(h);}
}
