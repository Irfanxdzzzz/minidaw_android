# Full-screen MIDI workspace

The project opens in the **arrangement**, with a narrow instrument rail, real MIDI note previews and a single transport. Tap a track/clip for local actions; double tap or choose **Edit** to open its dedicated piano roll. Back returns to the arrangement before returning to projects. Track/channel mapping, SoundFont programs, volume and pan are behind the arrangement's **More** menu rather than a permanent mixer or piano-roll sidebar.

Both surfaces support hold-and-drag rectangular selection in MIDI tick/pitch or tick/track space. The frame remains aligned with the workspace when it pans or zooms. Context actions adapt: Copy, Delete, Snap and Edit act on actual selected MIDI notes; after Copy, hold a destination to paste the detached clipboard. Multi-track frames retain relative rows, pitch/time/channels and exact note-off encoding; an invalid destination is rejected instead of silently flattening channels/tracks. Paste does not duplicate channel-wide automation. Undo/redo are in the project menu.

The piano roll starts with velocity, sustain and live keyboard lanes hidden. Open them in **Editing tools**, or tap Record to open the keyboard and record. Velocity edits actual note-on velocity. Sustain edits the selected channel's **CC64** events; the lane's own menu provides exact values, pedal-on/off at the cursor and deletion. Keyboard mode supports touch polyphony and an already-connected Android MIDI input port; MIDI is routed explicitly to the selected channel and retains incoming velocity and CC64. Pick the port before arming: open the right-side channel drawer, then **MIDI input**. Recording uses the Android MIDI event timestamp on the project's tempo map, keeping actual timing until explicit Snap. Untimestamped packets are stamped on receipt. Future events wait until due; Stop drains already-received due input and drops pending future events. A port disconnect releases its own keys and pedal, so you can continue a take by touch. Routed notes share the chosen output channel; overlapping instances of the same pitch are paired FIFO in MIDI. The project menu includes tempo, metronome, SF2 selection, rename, undo/redo and .mid export.

The interface has a neutral black Papiano-inspired palette, with color used for tracks and note data. The interaction design is informed by the [FL Studio Mobile editor manual](https://www.image-line.com/fl-studio-learning-content/fl-studio-mobile-online-manual/html/plugins/FL%20Studio%20Mobile_Editors.htm); implementation, layout and control drawings are original. No reference screenshots or musical passages are included.

## Verification

Run `:editor:testDebugUnitTest` for coordinate/snap and fragmented MIDI input tests. Run `:editor:connectedDebugAndroidTest` on a landscape-capable Android device for arrangement-to-roll context and double-tap navigation, accessible note creation/export, marked-frame clipboard flow and shared-channel sustain controls. The core note/frame smoke tests separately check preserved channel/track/velocity/timing, reverse and zero-width frames, detached clipboard, atomic paste and snap.

Physical device checks still needed:
- Fullscreen portrait project list → immersive landscape arrangement → double-tap roll → back to arrangement → projects; system bars restore on home.
- Long press and drag an arrangement and a piano-roll rectangle, including backwards direction and zoom/pan; Copy then hold a destination and Paste; inspect undo/redo.
- Tap a note, drag/resize it, and pinch or use the View menu. Use Select notes and Edit notes without interpreting the canvas.
- Track More → channel/program/volume/pan; two tracks sharing one channel share CC64, CC7, CC10 and Program Change. Verify independent instruments on a different channel with the actual SF2 engine.
- Open Velocity and Sustain only when needed; edit intermediate CC64 values in the exact list, move/delete points and inspect exported MIDI in another player.
- Live touch/hardware record, multi-touch/glissando, pedal toggling, disconnect and Android backgrounding. Pair BLE MIDI in Android settings first.
- TalkBack and large-font landscape: accessible track actions, selection list, exact notes/CC values, transport, menus, and export.

Source compilation and host smoke tests are not a substitute for physical touch, audio latency, real hardware routing or assistive-device testing.
