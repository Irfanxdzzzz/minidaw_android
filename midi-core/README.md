# MIDI core

Pure Kotlin/JVM 17; no Android, soundfont, audio or network dependency. The Android editor uses `MidiCodec.read`, `MidiProject`, `MidiEditor`, `MidiCodec.write`.

- SMF Type 0 and Type 1 with PPQ timebase. Export always Type 1. Reject malformed/truncated files, Type 2 and SMPTE rather than reinterpret. Input cap 32 MiB, 4,096 tracks, 1,000,000 events; event payload cap 1 MiB.
- Track is source event storage, not MIDI channel. Preserve note-on/off velocity, same-channel multiple tracks, different-instrument channels, controller and program/bank bytes, SysEx and unknown meta payloads. No musical guessing or automatic quantization. The original source file is not overwritten.
- Type 1 export normalizes tempo/time-signature events outside the first track into its conductor map, retaining the original tick and bytes. Conforming source files keep the original track placement. Channel events and other meta/SysEx are never relocated. EOT is canonicalized to final track duration if editing extends it.
- Notes are editable paired on/off events. Ambiguous note overlaps on one pitch/channel use stable same-track FIFO pairing first, then cross-track FIFO; unpaired source events are retained and reported, never given invented lengths.
- Shared channel controls and instruments are channel-wide. The explicit `setChannelProgram` writes bank MSB/LSB then Program Change before same-tick note-ons. `setChannelControl` replaces a chosen CC at that exact tick across shared tracks. Tempo changes and time signatures are project-wide; other timestamps are retained. No simulated sustain by changing note lengths.
- Seek restores channel setup and retriggers held and CC64-latched voices. It cannot recreate sample envelope/phase, historical timbre if a program changed while a voice remained sounding, or synth-specific SysEx effects. Dense ordinary CC automation is compacted; pathological RPN/NRPN histories or enormous active sets may exceed a synth's queue and must be surfaced rather than silently partially restored.
- SMF is raw MIDI data; its program and bank are encoded but it cannot embed SoundFont samples or guarantee identical sound in third-party players. GM-compatible playback depends on the destination synthesizer.

Run `:midi-core:midiSmokeTest` (also wired into check) to execute original synthetic exercise fixtures and independent javax.sound.midi verification on the host JVM.
