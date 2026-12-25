# MiniDAW Android

Standalone local-first MIDI editor prototype for Android. Separate application ID: `game.papiano.midieditor`. No sign-in, server, Internet permission, audio/video encoder, or production credentials.

## Workspace navigation (0.1.1)

- Portrait projects: create/open a local project, or use the top menu to import MIDI or choose a SoundFont. Rename and delete are in each project’s menu.
- Opening a project requests a fullscreen landscape arrangement. Tap track/clip for contextual actions; double-tap to open that track’s piano roll. Back returns to the arrangement before leaving the project.
- Hold and drag over the timeline or piano roll to mark an area; contextual copy, paste, snap and delete operate on selected notes, not unrelated channel automation. Accessible selection controls provide a non-gesture route.
- Playback/record transport stays visible. Project export, instrument/channel, volume, sustain, velocity and other editing controls appear when relevant through menus or panels rather than filling the workspace.
- Android system bars return on the portrait project screen. The landscape canvas is edge-to-edge, including the cutout area; interactive controls use local safe touch insets. The editor’s system bars can be revealed temporarily by swiping from the edge.

## Design and modules

- `app`: project home (portrait on phones), app-private storage, atomic save, Android SAF import/export and SoundFont selection; opens an immersive landscape arrangement.
- `editor`: reusable Kotlin/Compose piano-roll and interaction layer.
- `midi-core`: Kotlin/JVM MIDI model, SMF codec and editing logic, independent of Android UI.
- `audio`: Kotlin/JNI and native C++ realtime sample playback. MIDI files carry program, bank and control events—not audio samples. External MIDI playback needs a compatible instrument bank.

The app saves its own private project files and exports only Standard MIDI File Type 1 (.mid). Original files are never overwritten by editing. Distinct tracks may share one channel; channel volume, program, and sustain are channel-wide. Imported files retain their original track/channel data instead of guessing left or right hand. SF2 playback is local only; no SF3/SFZ or audio export claim.

## Build

Use JDK 21, Android SDK Platform 36, Build Tools 36, NDK 27.2.12479018, CMake 3.22.1 and the supplied Gradle Wrapper 9.5.0. Set ANDROID_HOME to Android SDK path.

```sh
bash ./gradlew :midi-core:check :audio:testDebugUnitTest :editor:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`. On Android 10+ (arm64-v8a, armeabi-v7a, or x86_64), install the debug APK and open MiniDAW. This is a debug-signed build, not a production release. No production signing key is included. Respect audio asset licensing and review the provenance file at `audio/ASSET_SOURCES.md` before distributing an APK.


## GitHub Actions (manual)

Open **Actions → Build Android debug APK → Run workflow**, choose the desired branch, and run. The job installs the pinned Android SDK/NDK/CMake versions through the official sdkmanager, runs the native SoundFont playback contract and JVM tests and compiles the Android instrumentation smoke tests, and builds a debug-signed APK. Download the `MiniDAW-debug-<run number>` artifact; it contains the APK and its SHA-256 checksum. The job retains artifacts for seven days and requires no repository secrets or release signing. Each ephemeral runner uses a debug key; APKs from separate runs may not install as updates to one another. Export important projects to MIDI before uninstalling a previous build. Consistent long-term updates require a privately managed signing key, not a key committed to this repository. It does not run automatically on pushes, install the app on a device, or publish a release.

The launcher smoke test can be executed on a USB-connected/emulated Android device with `bash ./gradlew :app:connectedDebugAndroidTest`. Building the test APK is not equivalent to passing the device test.
