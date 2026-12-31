# MiniDAW Android

Standalone local-first MIDI editor prototype for Android. Separate application ID: `game.papiano.midieditor`. No sign-in, server, Internet permission, audio/video encoder, or production credentials.

## Workspace navigation

- Portrait projects: create or reopen a local project, use the persistent **Import MIDI** row to choose a file from the Android system picker. Rename and delete are in each project’s menu.
- Opening a project requests a fullscreen landscape arrangement. Tap track/clip for contextual actions; double-tap to open that track’s piano roll. Back returns to the arrangement before leaving the project.
- Hold and drag over the arrangement or piano roll to mark an area. Tap a clip or note to select it. Drag its left or right bracket to change that edge, or drag the body to move it. When snap is enabled, a drag snaps its **distance** on release, so imported off-grid notes do not jump backward at the start of a drag. Explicit **Snap** quantizes the selected notes.
- **Copy** captures the selected notes; **Copy clip** captures the visible note material and the full clip length, including silence. **Paste** opens a movable preview. Drag it or use **Position** for an exact project tick, then **Place** to commit one undoable edit. **Cancel** leaves the project untouched. A clip copy owns its notes independently. Automation-only clips, takes with their own recorded pedal, and clips with releases on a different track cannot be duplicated as ordinary note clips. A note selection can preserve cross-track releases; it does not copy channel automation.
- New notes use the last chosen length or the last successful single-note resize. Use **Length** for precise values. At a clip edge the new note is shortened to fit; this does not change the preferred length for the next note.
- The arrangement's time scale and focus carry into the piano roll and pedal editor. Short clips keep dim, noneditable margins rather than zooming to fill the screen. Use Back to return to the arrangement. The transport stays visible. Tap or drag the lower-left velocity grip to reveal its lane. Play or hold the keys on the left of the roll. The keys follow active notes during playback.
- A channel with actual imported CC64 shows its sustain lane in the piano roll without creating a track or moving MIDI events. You can hide it per channel. Projected pedal events bound to a recording are shown without exposing fake editable points.
- Project export, instrument/channel, volume and other editing controls appear through relevant menus rather than filling the workspace.
- Android system bars return on the portrait project screen. The landscape canvas is edge-to-edge, including the cutout area; interactive controls use local safe touch insets. The editor’s system bars can be revealed temporarily by swiping from the edge.

## Design and modules

- `app`: project home (portrait on phones), app-private storage, atomic save, Android SAF MIDI import/export and built-in audio initialization; opens an immersive landscape arrangement.
- `editor`: reusable Kotlin/Compose piano-roll and interaction layer.
- `midi-core`: Kotlin/JVM MIDI model, SMF codec and editing logic, independent of Android UI.
- `audio`: Kotlin/JNI and native C++ realtime sample playback. MIDI files carry program, bank and control events—not audio samples. External MIDI playback needs a compatible instrument bank.

The app saves its own private project files and exports Standard MIDI File Type 1 (.mid) or stereo audio (.mp3 or .wav). **Project menu → Export MIDI** snapshots the current edit before opening Android’s save picker. If Android restarts the app while that picker is open, finishing Save still writes that same snapshot; cancelling leaves the project untouched. Original files are never overwritten by editing. Distinct tracks may share one channel; channel volume, program, and sustain are channel-wide. Imported files retain their original track/channel data instead of guessing left or right hand. Playback uses the bundled TimGM General MIDI SF2 bank only, with per-channel instrument selection. Custom bank import is not supported. Previous private bank copies and all project files remain untouched; upgrades select the bundled bank. MIDI bank and program events remain in exported files. No SF3/SFZ or custom SoundFonts. **Project menu → Export MP3** uses the same built-in instruments, event order, clip arrangement, mute and pedal behavior as playback, but never includes the metronome. It renders offline (48 kHz stereo, 192 kb/s CBR), can be canceled before choosing a destination, and writes through the Android document picker. MP3 is lossy audio, not an editable MIDI project. **Export WAV** renders lossless 48 kHz stereo 16-bit PCM from the same SoundFont arrangement, without MP3 encoding or padding. Allow about 11.52 MB per minute plus instrument release. Standard RIFF files are limited to 4 GiB; a project that cannot fit is rejected rather than truncated. No stems or video. Details and license: [Shine notice](audio/src/main/assets/licenses/Shine-NOTICE.txt).

## Arrangement editor

The arrangement contains editable clip ranges, including empty ranges. Split, move and trim/extend are non-destructive; hidden source notes remain in the private project so extending restores them. MIDI export renders the visible note regions into ordinary Type 1 events. Tapping the ruler marks a grid line. Use + to insert a one-bar clip (shorter before the next clip), then drag either edge without leaving the arrangement. Double-tap a clip to edit it. Channel CC64 stays independent of note clip edits. Select **Add pedal** on a channel, then + on its pedal row; pedal clips support the same split, resize, move, delete and undo actions, and open a bounded stepped CC64 editor. Splitting a continuous hold does not retrigger it; separating the halves releases the gap and restores the exact held value. A recorded take's pedal follows that take. Tempo, program and channel volume/pan are unaffected. Editing that would assign an ambiguous MIDI note-on/off pair is rejected atomically.

Add channel introduces a distinct MIDI instrument/channel. Add track within an existing channel adds an independent note track using that channel's instrument. Its Sustain Pedal row addresses the channel's actual CC64 stream, including imported intermediate values. Recording stays on the arrangement and commits a new same-channel take on Stop; an empty or cancelled take creates nothing. If a take supplies a pedal value at the same timestamp as backing automation, the audible result uses the take's value without rewriting the backing event. MP3 and WAV follow playback; MIDI preserves editable events.

## Build

Use JDK 21, Kotlin and Compose compiler 2.5.0, C++23, Android SDK Platform 36, Build Tools 36, NDK 30.0.16248370, CMake 3.22.1 and the supplied Gradle Wrapper 9.5.0. Set ANDROID_HOME to Android SDK path.

```sh
bash ./gradlew :midi-core:check :audio:testDebugUnitTest :editor:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assemblePerformance
```

Output: `app/build/outputs/apk/debug/app-debug.apk`. On Android 10+ (arm64-v8a, armeabi-v7a, or x86_64), install the debug APK and open MiniDAW. This is a debug-signed build, not a production release. No production signing key is included. Respect audio asset licensing and review the provenance file at `audio/ASSET_SOURCES.md` before distributing an APK.


## GitHub Actions

Open **Actions → Verify Android editor and build APKs → Run workflow**, then choose the branch. Maintainers can also trigger the same checks with a marked workflow update on `main`. The job builds the application and test APKs, runs the native and JVM tests, and boots an API 35 Android emulator for the connected UI tests before publishing APK artifacts.

Download `MiniDAW-performance-<run number>` or `MiniDAW-debug-<run number>` from a **successful** run. Both include SHA-256 checksums. The test-report artifact can also exist on failure and is not evidence that the build or UI checks passed. Artifacts use seven-day retention. The workflow does not publish a Play release. Emulator tests run against the debug build and do not establish real-phone performance, screen-reader usability, or exact behavior on a manufacturer's document picker.

## Release-like performance comparison (0.1.2)

[Performance verification](PERFORMANCE.md) documents the measured algorithmic bottlenecks, before/after host results, and the phone comparison procedure. Historical matched runs involving a custom bank swap are tied to their older tested source revisions; the current app uses only the bundled bank.

The manual Actions workflow also builds a separate, **non-debuggable, R8-optimized, debug-signed test APK** (`MiniDAW-performance-<run number>`). It installs as **MiniDAW Performance** with application ID `game.papiano.midieditor.perf`, alongside the normal MiniDAW package; no need to uninstall the existing app or lose its projects. Android keeps the two apps' files separate. To test a large real project, export its MIDI from the original app and import that file into the performance test app. No project files are deleted or migrated automatically.

The normal debug APK keeps application ID `game.papiano.midieditor`. Fresh GitHub runners may use different debug signing keys; do not uninstall an existing build with unsaved/unexported projects. The performance APK is for local testing, not Play Store publication or production signing. It is shell-profileable on an intentionally ADB-authorized test device. Debug/release-like comparison helps isolate debug overhead; it does not replace profiling actual rendering, indexing, and audio work.
