# Local audio validation

The sample renderer can be tested without Android, using real SoundFont PCM
data and isolated synthetic MIDI test events (not a song).

From the repository root:

```sh
g++ -std=c++23 -O2 -Wall -Wextra -pedantic \
  -Iaudio/src/main/cpp audio/src/main/cpp/sf2_engine.cpp \
  audio/src/test/cpp/sf2_engine_test.cpp -o /tmp/minidaw-sf2-test
/tmp/minidaw-sf2-test audio/src/main/assets/soundfonts/TimGM6mb.sf2
```

Validated: GM piano and viola use different sampled sound, velocity changes
level, simultaneous channels do not share notes/pedal/volume/pan, CC64 holds
released notes until pedal-up, stereo pan, native percussion metronome click,
missing-file rejection.

The standalone JVM `PlaybackPlanSmoke` exercises event order, tempo changes,
time signature/metronome, transport pause/seek, pedal-held note restoration,
extended recording timeline, stop and unavailable-output errors. It does not
pretend to exercise Android system audio.
Use the project's Kotlin compiler with Android 36 stubs and the `midi-core`
sources, then invoke `game.papiano.midieditor.audio.PlaybackPlanSmoke`.

Native output cross-compiled successfully for arm64-v8a, armeabi-v7a and x86_64,
using Android NDK r30 (30.0.16248370), C++23 and API 29 in a native CMake cross-build. Physical-device audio path, latency,
glitch/route recovery and TalkBack interaction still require Android testing.
