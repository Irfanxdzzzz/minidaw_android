# Performance assists: editable MIDI, not inferred performance

Both commands are explicit. They run off the UI thread and share ordinary Undo/Redo. They do not generate notes or change the instrument, timing, release velocity or CC7 volume.

* **Auto Velocity** is in the open Velocity lane's menu. With a selection it operates only on those whole notes; otherwise on whole notes in the current clip, separately for each MIDI channel. Simultaneous notes receive a common bounded adjustment, preserving voicing even near velocity 1 or 127. Rests divide phrases. Only passages with identical attack peaks are shaped: a mild time-position arch, or a slight taper for two attacks. Already expressive material is not flattened. Closely staggered attacks are not guessed to be chords. If there is nothing useful to change, no undo entry is created.
* **Auto Sustain** in the sustain-row menu uses arranged notes from *all* tracks on the channel. Temporary audition mute does not rewrite the song or exclude a source. GM drums and non-default/ambiguous SMF ports are not auto-pedaled. It proposes a small pedal catch after an attack, releasing at the next attack; long gaps, detached notes and instrument/reset boundaries are not bridged. A final chord with staggered releases may hold until its last release. An authored pedal clip keeps its original visible range and position. Holds use actual paired CC64 down/up messages; no note ends are lengthened. Existing CC64, including half-pedal, recorded and hidden source data, blocks automatic editing. Delete is a separate explicit action. No stuck pedal is left at the end.

These are conservative suggestions, not recovery of unknown score markings. Their bounds (velocity units, gap cap, delay range) are design parameters, not published universal values. A sparse melody, intentionally expressive performance, or staccato study may legitimately receive no edits.

## Research before implementation

- [MIDI Association: Control Change table](https://midi.org/midi-1-0-control-change-messages): damper/sustain is channel CC64; 0–63 is off and 64–127 on.
- [Bresin, Friberg & Sundberg: Director Musices](https://www.diva-portal.org/smash/get/diva2%3A1246181/FULLTEXT01.pdf): rule-based expressive performance includes phrase shaping of sound level. A phrase curve is a style choice; undisclosed phrases cannot be known from MIDI alone.
- [Goebl: Melody lead in piano performance](https://doi.org/10.1121/1.1376133): performance research on melody voicing and timing within chords. The assist leaves existing balance and onsets alone; it does not assume the highest pitch is the melody.
- [Baylor University Piano Basics: The Pedals](https://openbooks.library.baylor.edu/pianobasics/chapter/pedal/): coordinating attack, lift and re-engagement avoids blurring changes of harmony.
- [Repp: The effect of tempo on pedal timing in piano performance](https://pubmed.ncbi.nlm.nih.gov/9342960/): measured pedal timing is neither a constant number of milliseconds nor simply a fixed fraction of a beat. The assist bounds its tempo-aware delay and refuses to infer pedal through extended rests.
