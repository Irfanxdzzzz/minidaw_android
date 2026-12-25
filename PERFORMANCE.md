# Performance verification — 0.1.2

The reported 0.1.1 lag was not attributed to debug mode alone. The old editor
performed full MIDI event-prefix scans for channel state, full note scans for
viewport drawing, expensive lazy revision indexes on the UI thread, and frequent
whole-screen playhead recomposition. Dense synthetic MIDI fixtures reproduced
these algorithmic bottlenecks independently of the Android device.

## What changed

- Immutable tick/pitch/track interval indexes, exact note IDs, indexed controller
  and meter/tempo state, with reusable unaffected-track data across edits.
- Background initial model/index preparation and a serialized background edit
  worker; the app shell observes only the open project identity, not every edit.
- Background, conflated viewport previews with bounded display budgets. A new
  viewport transforms the last prepared actual sample while its latest sample
  is prepared. Exact note hit/selection/edit/export always use complete data,
  never the bounded display sample.
- Draw-only moving cursor and explicit isolated static/dynamic graphics layers,
  static/active key rendering, no idle frame polling.
- Continuous focal-point zoom, collision-aware ruler label cadence; 90 ruler
  width/zoom/offset regression combinations, including 100 meter changes.
- Cached playback preparation, lock-free position reads, scheduled event
  deadlines, ordered native MIDI batches and reduced idle control wakeups.
- One coalescing autosave writer instead of cancelling and queuing repeated
  full-file serializations. Audio and final persistence shutdown off UI.

## Synthetic host measurements (not Android FPS)

The fixtures use arbitrary generated test notes and contain no imported music.
Measurements used the exact prior 0.1.1 source and the 0.1.2 core on a shared
Linux host. Wall-clock timings vary with contention and JIT warm-up. They
demonstrate the algorithmic changes, not a promised latency or frame rate on
any phone.

| 100,000-note chart operation | 0.1.1 | 0.1.2 |
|---|---:|---:|
| Exact one-track viewport query, p95 | 18.535 ms | 0.081 ms |
| Dense display preview, p95 | 120.287 ms | 0.744 ms |
| All-channel state lookup, p95 | 39.287 ms | 0.157 ms |
| Single velocity edit + revision/index warm | 2,194 + 2,540 ms | 78.4 + 97.4 ms |

A separate paired check alternated linear reference and indexed operations
inside the same process on the same final model to reduce cross-run contention:
at 100k notes p95 exact roll 3.036 → 0.042 ms, all-track 4.410 → 1.073 ms,
dense viewport 63.973 → 7.742 ms. Fixed index overhead can make some tiny
10k-chart queries slightly slower; the benefit is avoiding large-file
frame-critical scans, not making every micro-operation faster.

Other host checks: 180 arrangement pan queries across 100k notes took 716 ms
before vs 27 ms after in a separate indexed test; a 50k-note transport plan
median cold construction was 42.45 → 16.47 ms, cached repeat roughly
0.001–0.003 ms. Sparse 500 ms transport playback required 142 fixed scheduler
wakeups before vs 9 deadline wakeups after. A 1,000-edit autosave burst collapses
to one newest pending snapshot, without overlapping writers. Native batched
messages produced bit-identical PCM to ordered single messages in the native
host regression.

All input/output correctness checks use actual MIDI data and independent SMF
parsing; the test source `midi-core/src/test/kotlin/game/papiano/midieditor/midi/MidiPerformanceBench.kt`
contains the synthetic benchmark. The regression suite also checks frame edits,
channel/program/CC64 preservation, sustain spans/half-pedal, undo/redo and
batch recording.

## Verify on an Android phone

Install the separate **MiniDAW Performance** APK from the manual Actions
workflow to compare the non-debuggable, R8-optimized build without removing the
existing MiniDAW app. Import an exported copy of the same MIDI file (the original
project remains in the old app). Test panning and focal pinch at dense and sparse
zoom, opening a distant clip, selecting/copying a frame, velocity and sustain
editing, live record and playback. Compare with the original app on the same
device, Android version and input file. Host measurements are not physical-device
FPS, audio latency, or TalkBack validation.
