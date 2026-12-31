# Current performance audit

For the same candidate commit that runs correctness CI, use both commit markers
`[minidaw-ci] [minidaw-perf-ab]` and a workflow-file change on an allowed
branch. Alternatively dispatch with `run_current_perf_ab=true`. This is a
separate job after debug-apk; the noon historical pair is **not** a current comparison.

Only the disposable API 35 emulator is touched. The workflow verifies the #80
baseline archive and APK, candidate artifact + source commit from the same run,
fixture cardinality via independent Java MIDI decoder, and package identity.
Actual minified APKs are fresh-installed in **A/B/B/A** order. Each visit has
one excluded warm-up and three recorded repetitions per action. The real
DocumentsUI imports 16,384 generated test notes, with two channels and pedal.
The tiny self-targeted instrumentation driver has no permissions or APK hooks.
It sends real Android touch events on a schedule, including simultaneous pinch, and
reports device monotonic start/end. The app handles the gestures normally.

The retained JSON and raw reports cover arrangement, piano roll and velocity
pinch, velocity drawing, and separately steady UI rendering during playback.
The roll and velocity should both visibly change when pinched from either pane;
their first-channel ink must survive, and the panel geometry must not change.
These are settled checkpoints. Existing connected tests independently verify
project/viewport/colored landmarks with fingers **still down**. Neither test
claims to certify every display frame on a physical phone.

`comparison.json` shows each visit, valid sample counts, deadline misses,
frame-duration p95, an explicitly labeled first-completion proxy, and actual
presentation rate **only** if sufficient presentation timestamps exist.
Per-visit medians/spread are shown before a direction label. Disagreeing or
overlapping pairs, unequal gesture durations, missing frames or geometry
differences must not be advertised as speedups. No fixed FPS promise or
absolute time gate. A candidate slower in both orders beyond visit spread, with all
six warm per-gesture p95 values worse than all six baseline values, fails the
matched job after raw and summary evidence is saved. A green run can still be
inconclusive, never proof of physical-device smoothness. Playback UI frames aren't acoustic latency. The detailed
raw per-visit snapshots in `memory-comparison.json` are settled process
PSS/RSS, not peaks or a memory-leak test.

Baseline evidence in the older #80 correctness artifact (18259862043) was a
tiny uncontrolled minified smoke interval: 18/18 HWUI deadline misses,
p50 69 ms, p95 129 ms on the CI emulator. It included the velocity panel's
open/expand/restore route and observation overhead; it is **not** the comparative
baseline. Only a completed matched run produces a baseline/candidate result.
