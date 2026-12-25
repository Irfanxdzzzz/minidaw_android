# Landscape editor

An original Compose touch UI with a tick-domain MIDI model. Interaction inspiration:
[Image-Line's FL Studio Mobile editor manual](https://www.image-line.com/fl-studio-learning-content/fl-studio-mobile-online-manual/html/plugins/FL%20Studio%20Mobile_Editors.htm).
Long press and drag for a rectangular note selection; release to offer Copy, Snap and Delete. After Copy, long press a destination to paste at its tick and pitch. A non-gesture selection list and exact-value note editor provide alternatives. The velocity panel changes note-on velocity directly, without changing note duration. The CC64 lane edits the selected MIDI channel, not the selected track alone; precise sustain values can be authored in the CC list. MIDI channel/track identity and imported event structure are kept separate. All rendered controls are original code, not images or copied visual assets.

Keyboard mode supports touch polyphony and a connected Android MIDI input port. MIDI input is explicitly routed to the selected channel, preserving incoming note velocity and CC64 values; no automatic hand/channel detection. Record stores performance timing without auto-snap. Stop or leave the editor to close held notes and pedal. Audio preview is actual SoundFont playback (engine module); exported MIDI does not embed sample data.

## Device verification checklist

Run `:editor:testDebugUnitTest` for coordinate/snap and fragmented MIDI input packet tests. Run `:editor:connectedDebugAndroidTest` on a landscape-capable device to exercise the real editor's accessible note entry and Export callback.

Physical device checks still needed:
- Tap to add a note; drag its body to move pitch/time; pull its right edge to resize. Pinch is not required: horizontal and pitch zoom buttons are provided.
- Hold/drag over several notes, Copy, hold destination, Paste; undo and redo each commit. Snap only selected notes and confirm original live-recorded timing is unchanged until Snap.
- Choose a note through the Notes list; edit channel, start/end ticks and velocity. Select several via Select list and adjust velocity together.
- Two tracks sharing one channel should share CC64, CC7, CC10 and Program Change. Use a second channel with a different instrument and verify independent sound.
- Add sustain values 127 and 0 on a channel and an intermediate value (e.g. 45) using the exact CC list; drag/relocate and delete CCs. Export and inspect in another MIDI-capable player.
- Live record on touch piano; use multiple fingers, slide between keys, stop with a key held, and toggle pedal. Test hardware MIDI note-on zero, USB/BLE device disconnect, and Android backgrounding. Pair BLE MIDI in Android system settings before opening the input list.
- TalkBack: choose track/channel, edit exact note values, select multiple notes, choose GM program/bank, and export entirely without interpreting the canvas visually.
- Verify compact landscape widths, larger font scaling, tap targets and dialog scroll behavior.

The editor's current checks are local source compilation and smoke tests; physical touch latency, external controller routing and assistive-device behavior require Android testing.
