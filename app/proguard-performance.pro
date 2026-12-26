# AndroidViewModel saved-state constructor is looked up by the framework.
-keepclassmembers class game.papiano.midieditor.AppModel {
    public <init>(android.app.Application,androidx.lifecycle.SavedStateHandle);
}
# The audio library's consumer rule keeps its NativeAudio JNI bridge.
