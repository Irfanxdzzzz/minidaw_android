# MiniDAW Android

Standalone local-first MIDI editor prototype for Android. Separate application ID: `game.papiano.midieditor`. No sign-in, server, Internet permission, audio/video encoder, or production credentials.

## Workspace navigation (0.1.3)

- Portrait projects: create or reopen a local project, use the persistent **Import MIDI** row to choose a file from the Android system picker, or open the top menu to choose a SoundFont. Rename and delete are in each project’s menu.
- Opening a project requests a fullscreen landscape arrangement. Tap track/clip for contextual actions; double-tap to open that track’s piano roll. Back returns to the arrangement before leaving the project.
- Hold and drag over the timeline or piano roll to mark an area; contextual copy, paste, snap and delete operate on exact selected notes, not unrelated channel automation. Accessible selection controls provide a non-gesture route.
- Swipe the piano-roll top grip down to return to arrangement. Swipe/drag the bottom title grip up to reveal the playing keyboard; the separate **Velocity** grip immediately above the transport opens its own lane. Tap alternatives are available for accessibility.
- Sustain is a dedicated editable CC64 step/hold lane, with on/off spans rather than a generic constant pedal slider. The velocity lane, sustain lane and playable keyboard have independent controls.
- Pinch zoom follows the focal tick/pitch continuously and ruler labels thin out when space is limited. The transport stays compact; non-gesture menu alternatives are available.
- Project export, instrument/channel, volume and other editing controls appear through relevant menus rather than filling the workspace.
- Android system bars return on the portrait project screen. The landscape canvas is edge-to-edge, including the cutout area; interactive controls use local safe touch insets. The editor’s system bars can be revealed temporarily by swiping from the edge.

## Design and modules

- `app`: project home (portrait on phones), app-private storage, atomic save, Android SAF import/export and SoundFont selection; opens an immersive landscape arrangement.
- `editor`: reusable Kotlin/Compose piano-roll and interaction layer.
- `midi-core`: Kotlin/JVM MIDI model, SMF codec and editing logic, independent of Android UI.
- `audio`: Kotlin/JNI and native C++ realtime sample playback. MIDI files carry program, bank and control events—not audio samples. External MIDI playback needs a compatible instrument bank.

The app saves its own private project files and exports only Standard MIDI File Type 1 (.mid). **Project menu → Export MIDI** snapshots the current edit before opening Android’s save picker. If Android restarts the app while that picker is open, finishing Save still writes that same snapshot; cancelling leaves the project untouched. Original files are never overwritten by editing. Distinct tracks may share one channel; channel volume, program, and sustain are channel-wide. Imported files retain their original track/channel data instead of guessing left or right hand. SF2 playback is local only; no SF3/SFZ or audio export claim.

## Arrangement editor (0.1.4)

The arrangement contains editable clip ranges, including empty ranges. Split, move and trim/extend are non-destructive; hidden source notes remain in the private project so extending restores them. MIDI export renders the visible note regions into ordinary Type 1 events. Tapping the ruler marks a grid line. Use + to insert a one-bar clip (shorter before the next clip), then drag either edge without leaving the arrangement. Double-tap a clip to edit it. Channel CC64 stays independent of note clip edits. Select **Add pedal** on a channel, then + on its pedal row; pedal clips support the same split, resize, move, delete and undo actions, and open a bounded stepped CC64 editor. Splitting a continuous hold does not retrigger it; separating the halves releases the gap and restores the exact held value. Existing recorded take automation stays timeline-local. Tempo, program and channel volume/pan are unaffected. Editing that would assign an ambiguous MIDI note-on/off pair is rejected atomically.

Add channel introduces a distinct MIDI instrument/channel. Add track within an existing channel adds an independent note track using that channel's instrument. Its Sustain Pedal row addresses the channel's actual CC64 stream, including imported intermediate values. Recording stays on the arrangement and commits a new same-channel take on Stop; an empty or cancelled take creates nothing. At an identical controller timestamp, the latest actual recorded value replaces the previous value as part of the same undo step. Export remains MIDI only.

## Build

Use JDK 21, Android SDK Platform 36, Build Tools 36, NDK 27.2.12479018, CMake 3.22.1 and the supplied Gradle Wrapper 9.5.0. Set ANDROID_HOME to Android SDK path.

```sh
bash ./gradlew :midi-core:check :audio:testDebugUnitTest :editor:testDebugUnitTest :app:testDebugUnitTest :app:assembleDebug :app:assemblePerformance
```

Output: `app/build/outputs/apk/debug/app-debug.apk`. On Android 10+ (arm64-v8a, armeabi-v7a, or x86_64), install the debug APK and open MiniDAW. This is a debug-signed build, not a production release. No production signing key is included. Respect audio asset licensing and review the provenance file at `audio/ASSET_SOURCES.md` before distributing an APK.


## GitHub Actions

Open **Actions → Verify Android editor and build APKs → Run workflow**, then choose the branch. Maintainers can also trigger the same checks with a marked workflow update on `main`. The job builds the application and test APKs, runs the native and JVM tests, and boots an API 35 Android emulator for the connected UI tests before publishing APK artifacts.

Download `MiniDAW-performance-<run number>` or `MiniDAW-debug-<run number>` from a **successful** run. Both include SHA-256 checksums. The test-report artifact can also exist on failure and is not evidence that the build or UI checks passed. Artifacts use seven-day retention. The workflow does not publish a Play release. Emulator tests run against the debug build and do not establish real-phone performance, screen-reader usability, or exact behavior on a manufacturer's document picker.

## Release-like performance comparison (0.1.2)

[Performance verification](PERFORMANCE.md) documents the measured algorithmic bottlenecks, before/after host results, and the phone comparison procedure.

The manual Actions workflow also builds a separate, **non-debuggable, R8-optimized, debug-signed test APK** (`MiniDAW-performance-<run number>`). It installs as **MiniDAW Performance** with application ID `game.papiano.midieditor.perf`, alongside the normal MiniDAW package; no need to uninstall the existing app or lose its projects. Android keeps the two apps' files separate. To test a large real project, export its MIDI from the original app and import that file into the performance test app. No project files are deleted or migrated automatically.

The normal debug APK keeps application ID `game.papiano.midieditor`. Fresh GitHub runners may use different debug signing keys; do not uninstall an existing build with unsaved/unexported projects. The performance APK is for local testing, not Play Store publication or production signing. It is shell-profileable on an intentionally ADB-authorized test device. Debug/release-like comparison helps isolate debug overhead; it does not replace profiling actual rendering, indexing, and audio work.
