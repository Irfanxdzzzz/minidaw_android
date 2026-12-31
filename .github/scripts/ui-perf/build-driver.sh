#!/usr/bin/env bash
# Test-only self-instrumentation. Never signs/modifies the target APK.
set -euo pipefail
out="$1"
here=$(cd "$(dirname "$0")" && pwd)
sdk="$ANDROID_HOME/build-tools/36.0.0"
android="$ANDROID_HOME/platforms/android-36/android.jar"
mkdir -p "$out/classes" "$out/dex"
javac --release 8 -cp "$android" -d "$out/classes" "$here/Gesture.java"
"$sdk/d8" --lib "$android" --min-api 28 --output "$out/dex" "$out/classes/qa/minidaw/input/Gesture.class"
"$sdk/aapt2" link --manifest "$here/AndroidManifest.xml" --min-sdk-version 28 --target-sdk-version 35 -I "$android" -o "$out/shell.apk"
(cd "$out/dex"; zip -q -j "$out/shell.apk" classes.dex)
"$sdk/zipalign" -f 4 "$out/shell.apk" "$out/aligned.apk"
keytool -genkeypair -keystore "$out/disposable.p12" -alias runner -storepass disposable -keypass disposable -dname CN=LocalPerfDriver -keyalg RSA -keysize 2048 -validity 1
"$sdk/apksigner" sign --ks "$out/disposable.p12" --ks-pass pass:disposable --out "$out/driver.apk" "$out/aligned.apk"
