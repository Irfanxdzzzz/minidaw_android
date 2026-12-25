package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import javax.sound.midi.MetaMessage
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage

/** Original isolated exercise notes only. Runs independently of Android and any external score. */
object MidiCoreSmoke {
    @JvmStatic fun main(args: Array<String>) {
        val checks = listOf(
            "Type0 running status and raw events" to ::runningStatus,
            "Type1 shared channels / independent GM parser" to ::instrumentRouting,
            "Edit, tempo, sustain and independent export" to ::editorExport,
            "Edit selection, undo/redo and copy" to ::editing,
            "Seek with real pedal release" to ::seek,
            "Tempo maps and time signature" to ::tempoMaps,
            "Unexpected note pairing preserved" to ::pairing,
            "Invalid input rejection" to ::invalid,
            "Cross-tick retrigger" to ::retrigger,
            "Empty project and embedded header" to ::empty,
            "Channel-wide setup and detached paste" to ::channelWide,
            "Type1 conductor normalization" to ::conductor,
            "Dense seek compaction" to ::denseSeek
        )
        checks.forEach { (name, test) -> test(); println("PASS: $name") }
        println("${checks.size} MIDI core smoke groups passed")
    }
    private fun bytes(vararg b: Int) = b.map { it.toByte() }.toByteArray()
    private fun smf(format: Int, ppq: Int, vararg tracks: ByteArray, extra: ByteArray = ByteArray(0)): ByteArray {
        val b = ByteArrayOutputStream()
        val d = DataOutputStream(b)
        d.writeBytes("MThd"); d.writeInt(6 + extra.size); d.writeShort(format)
        d.writeShort(tracks.size); d.writeShort(ppq); d.write(extra)
        tracks.forEach { d.writeBytes("MTrk"); d.writeInt(it.size); d.write(it) }
        return b.toByteArray()
    }
    private fun messages(p: MidiProject) =
        p.tracks.map { t -> t.events.sortedBy { it.tick }.map { it.tick to it.message } }
    private fun expectFailure(f: () -> Unit) {
        var failed = false
        try { f() } catch (_: IllegalArgumentException) { failed = true }
        check(failed) { "Expected explicit MIDI input failure" }
    }
    private fun runningStatus() {
        val src = smf(0, 480, bytes(
            0, 0xff, 0x03, 3, 'A'.code, 'B'.code, 'C'.code,
            0, 0xb3, 0, 2, 0, 32, 5, 0, 0xc3, 41,
            0, 0x93, 60, 101, 1, 62, 74,
            2, 0xb3, 64, 91, 3, 0x83, 60, 33,
            4, 62, 11, 1, 0xb3, 64, 0,
            0, 0xff, 0x7f, 3, 0x80, 0x00, 0xff,
            0, 0xf0, 3, 0x7d, 0x01, 0xf7,
            127, 0xff, 0x2f, 0
        ))
        val p = MidiCodec.read(src, "exercise")
        check(p.tracks.single().name == "ABC")
        check(p.notes().map { it.velocity } == listOf(101, 74))
        check(p.notes().map { it.endTick } == listOf(6L, 10L))
        check(p.notes().all { it.channel == 3 })
        check(p.channelStateAt(0)[3].program == 41)
        check(p.channelStateAt(0)[3].bankMsb == 2 && p.channelStateAt(0)[3].bankLsb == 5)
        check(p.channelStateAt(6)[3].sustain == 91)
        check(p.durationTicks == 138L)
        val encoded = MidiCodec.write(p)
        check(MidiSystem.getMidiFileFormat(ByteArrayInputStream(encoded)).type == 1)
        val round = MidiCodec.read(encoded)
        check(messages(p) == messages(round))
    }
    private fun instrumentRouting() {
        val left = bytes(
            0, 0xff, 0x03, 1, 'L'.code,
            0, 0xff, 0x51, 3, 7, 0xa1, 0x20,
            0, 0xc0, 0, 0, 0xb0, 64, 127,
            0, 0x90, 48, 50, 10, 0x80, 48, 0,
            20, 0xb0, 64, 0, 0, 0xff, 0x2f, 0
        )
        val right = bytes(
            0, 0xff, 0x03, 1, 'R'.code, 0, 0x90, 64, 90,
            20, 0x90, 64, 0, 0, 0xff, 0x2f, 0
        )
        val viola = bytes(
            0, 0xff, 0x03, 1, 'V'.code,
            0, 0xb1, 0, 0, 0, 0xb1, 32, 0, 0, 0xc1, 41,
            0, 0x91, 57, 112, 20, 0x81, 57, 0, 0, 0xff, 0x2f, 0
        )
        val p = MidiCodec.read(smf(1, 480, left, right, viola))
        check(p.tracks.size == 3)
        check(p.notes().map { it.channel } == listOf(0, 0, 1))
        val encoded = MidiCodec.write(p)
        val seq = MidiSystem.getSequence(ByteArrayInputStream(encoded))
        check(seq.resolution == 480 && seq.tracks.size == 3)
        val events = seq.tracks.map { t -> (0 until t.size()).map { t.get(it) } }
        fun at(track: Int, tick: Long, command: Int, ch: Int, d1: Int, d2: Int): Boolean =
            events[track].any { e ->
                val m = e.message as? ShortMessage
                e.tick == tick && m?.command == command && m.channel == ch &&
                    m.data1 == d1 && m.data2 == d2
            }
        check(at(0, 0, 0xc0, 0, 0, 0))
        check(at(1, 0, 0x90, 0, 64, 90))
        check(at(2, 0, 0xc0, 1, 41, 0))
        check(at(0, 0, 0xb0, 0, 64, 127))
        check(at(0, 30, 0xb0, 0, 64, 0))
        check(messages(p) == messages(MidiCodec.read(encoded)))
    }
    private fun editorExport() {
        val editor = MidiEditor(MidiProject.blank("Original exercise"))
        val piano = editor.project.tracks.first().id
        val viola = editor.addTrack("Strings", 1, 41)
        val note = editor.insertNote(piano, 0, 61, 3, 97, 12)
        editor.updateNote(note, velocity = 117)
        editor.insertNote(viola, 1, 56, 5, 99, 67)
        editor.setControl(piano, 0, 0, 7, 78)
        editor.setControl(piano, 0, 0, 10, 24)
        editor.setControl(piano, 0, 10, 64, 101)
        editor.setControl(piano, 0, 109, 64, 0)
        editor.setProgram(viola, 1, 0, 41, 3, 7)
        editor.setTempo(piano, 0, 90.0)
        editor.setTimeSignature(piano, 0, 3, 2)
        val file = MidiCodec.write(editor.project)
        val seq = MidiSystem.getSequence(ByteArrayInputStream(file))
        val p = MidiCodec.read(file, editor.project.name)
        check(seq.tracks.size == 2)
        check(p.notes().map { it.startTick } == listOf(3L, 5L))
        check(p.notes().map { it.endTick } == listOf(97L, 99L))
        check(p.notes().map { it.velocity } == listOf(117, 67))
        val a = p.channelStateAt(100)[0]
        check(a.volume == 78 && a.pan == 24 && a.sustain == 101)
        val b = p.channelStateAt(100)[1]
        check(b.bankMsb == 3 && b.bankLsb == 7 && b.program == 41)
        check(p.channelStateAt(109)[0].sustain == 0)
        val independent = (0 until seq.tracks[1].size()).map { seq.tracks[1].get(it).message }
            .filterIsInstance<ShortMessage>()
        check(independent.take(3).map { it.command to it.data1 } ==
            listOf(0xb0 to 0, 0xb0 to 32, 0xc0 to 41))
        val meta = (0 until seq.tracks[0].size()).map { seq.tracks[0].get(it).message }
            .filterIsInstance<MetaMessage>()
        check(meta.any { it.type == 0x58 && it.data[0].toInt() == 3 })
        check(p.bpmAt(0) in 89.99..90.01)
    }
    private fun editing() {
        val editor = MidiEditor(MidiProject.blank("A"))
        val track = editor.project.tracks[0].id
        val first = editor.insertNote(track, 0, 61, 2, 10, 123)
        val second = editor.insertNote(track, 0, 64, 15, 25, 1)
        val before = editor.project
        editor.editNotes(listOf(first, second)) { n ->
            n.copy(startTick = n.startTick + 5, endTick = n.endTick + 5, velocity = n.velocity.coerceIn(10, 100))
        }
        check(editor.undo() && editor.project == before)
        check(editor.redo() && editor.project.notes().map { it.startTick } == listOf(7L, 20L))
        val moved = editor.project
        val track2 = editor.addTrack("Other", 2, 45)
        val copied = editor.copyNotes(editor.project.notes(), track2, 25, 1, 2)
        check(copied.size == 2 && editor.project.notes().size == 4)
        check(editor.undo() && editor.project.notes().size == 2)
        check(editor.undo() && editor.project == moved)
        editor.renameTrack(track, "Renamed")
        check(!editor.canRedo && MidiCodec.read(MidiCodec.write(editor.project)).tracks[0].name == "Renamed")
        editor.deleteNotes(editor.project.notes())
        check(editor.project.notes().isEmpty())
        check(editor.undo() && editor.project.notes().size == 2)
        expectFailure { editor.updateNote(first, key = 70) } // stale note
    }
    private fun seek() {
        val e = MidiEditor(MidiProject.blank("Pedal"))
        val t = e.project.tracks.first().id
        e.insertNote(t, 0, 60, 5, 15, 70)
        e.setControl(t, 0, 10, 64, 80)
        e.setControl(t, 0, 25, 64, 0)
        e.insertNote(t, 0, 67, 16, 40, 55)
        val x = e.project.seekMessages(20)
        check(x.any { it.command == 0xb0 && it.data1 == 64 && it.data2 == 80 })
        val voices = x.filter { it.isNoteOn || it.isNoteOff }
        check(voices.map { Triple(it.command, it.data1, it.data2) } ==
            listOf(Triple(0x90, 60, 70), Triple(0x80, 60, 0), Triple(0x90, 67, 55)))
        check(e.project.seekMessages(25).any { it.isNoteOn && it.data1 == 60 })
        check(e.project.seekMessages(26).none { it.isNoteOn && it.data1 == 60 })
        check(e.project.seekMessages(5).none { it.isNoteOn })
        check(e.project.seekMessages(41).none { it.isNoteOn })
    }
    private fun tempoMaps() {
        val e = MidiEditor(MidiProject.blank("Tempo"))
        val t = e.project.tracks.first().id
        e.setTempo(t, 480, 60.0)
        e.setTempo(t, 960, 150.0)
        check(e.project.microsAtTick(480) == 500_000L)
        check(e.project.microsAtTick(960) == 1_500_000L)
        check(e.project.microsAtTick(1440) == 1_900_000L)
        check(e.project.tickAtMicros(1_500_000) == 960L)
        check(e.project.tickAtMicros(499_999) == 479L)
        e.setTimeSignature(t, 480, 6, 3)
        check(e.project.timeSignatureEvents().last().denominator == 8L)
        val fractional = MidiProject("Subtick", 32767, listOf(MidiTrack(0, "A",
            listOf(MidiEvent(2L, 0, MidiMessage.Meta(0x51, listOf(0, 0, 1)))))))
        check(fractional.microsAtTick(2) == 30L)
        check(fractional.microsAtTick(fractional.tickAtMicros(100)) <= 100)
    }
    private fun pairing() {
        val first = bytes(0, 0x90, 60, 99, 0, 0x90, 61, 20, 0, 0xff, 0x2f, 0)
        val other = bytes(10, 0x80, 60, 0, 0, 0xff, 0x2f, 0)
        val p = MidiCodec.read(smf(1, 480, first, other))
        check(p.notes().single().offTrackId != p.notes().single().trackId)
        check(p.unmatchedNoteEvents().single().event.message == MidiMessage.Channel(0x90, 61, 20))
        val round = MidiCodec.read(MidiCodec.write(p))
        check(messages(p) == messages(round))
        val e = MidiEditor(p)
        expectFailure { e.setTrackChannel(p.tracks[0].id, 0, 1) }
        e.deleteNote(p.notes().single())
        check(e.project.unmatchedNoteEvents().size == 1 && e.project.notes().isEmpty())
    }
    private fun invalid() {
        val end = bytes(0, 0xff, 0x2f, 0)
        listOf(
            ByteArray(0), smf(2, 480, end), smf(0, 0xe728, end), smf(0, 480, end, end),
            smf(0, 480, bytes(0, 60, 100, 0, 0xff, 0x2f, 0)),
            smf(1, 480, bytes(0x80, 0x80, 0x80, 0x80, 0, 0xff, 0x2f, 0)),
            smf(1, 480, bytes(0, 0x90, 60, 0xff)),
            smf(1, 480, bytes(0, 0x90, 60, 1)),
            smf(1, 480, bytes(0, 0xff, 0x51, 3, 0, 0, 0, 0, 0xff, 0x2f, 0)),
            smf(1, 480, end + end), smf(1, 480, end).dropLast(1).toByteArray(),
            smf(1, 480, end) + bytes(0)
        ).forEach { file -> expectFailure { MidiCodec.read(file) } }
        val e = MidiEditor(MidiProject.blank("A"))
        val t = e.project.tracks.first().id
        expectFailure { e.insertNote(t, 0, 128, 0, 1, 80) }
        expectFailure { e.insertNote(t, 0, 60, 0, 1, 0) }
        expectFailure { e.setControl(t, 0, -1, 64, 127) }
        expectFailure { e.setTempo(t, 0, 0.0) }
    }
    private fun retrigger() {
        val e = MidiEditor(MidiProject.blank("A"))
        val t = e.project.tracks.first().id
        e.insertNote(t, 0, 60, 10, 20, 80)
        e.insertNote(t, 0, 60, 5, 10, 50)
        val at = e.project.timeline().filter { it.event.tick == 10L }
            .map { it.event.message }.filterIsInstance<MidiMessage.Channel>()
        check(at.map { it.command } == listOf(0x80, 0x90))
        check(e.project.notes().map { it.startTick to it.endTick } == listOf(5L to 10L, 10L to 20L))
        check(MidiCodec.read(MidiCodec.write(e.project)).notes().map { it.velocity } == listOf(50, 80))
    }
    private fun empty() {
        val p = MidiCodec.read(smf(1, 960, bytes(0, 0xff, 0x2f, 0), extra = bytes(1, 2)))
        check(p.notes().isEmpty() && p.headerExtra == listOf(1, 2))
        check(MidiCodec.read(MidiCodec.write(p)).headerExtra == p.headerExtra)
        check(MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(MidiProject.blank("Blank")))).tracks.size == 1)
    }
    private fun channelWide() {
        val ed = MidiEditor(MidiProject.blank("Shared"))
        val a = ed.project.tracks[0].id
        val b = ed.addTrack("Other hand", 0)
        check(ed.project.tracks[1].events.any {
            (it.message as? MidiMessage.Meta)?.type == 0x20 &&
                (it.message as MidiMessage.Meta).data == listOf(0)
        })
        val first = ed.insertNote(a, 0, 60, 0, 20, 92)
        ed.setProgram(b, 0, 0, 41)
        ed.setControl(b, 0, 0, 64, 0)
        ed.setControl(a, 0, 0, 64, 127)
        ed.setChannelProgram(b, 0, 0, 40, 7, 9)
        ed.setChannelControl(b, 0, 0, 64, 83)
        val state = ed.project.channelStateAt(0)[0]
        check(state.program == 40 && state.bankMsb == 7 && state.bankLsb == 9 && state.sustain == 83)
        val current = ed.project.timeline().filter { it.event.tick == 0L }
            .map { it.event.message }.filterIsInstance<MidiMessage.Channel>()
        check(current.count { it.command == 0xc0 } == 1)
        check(current.count { it.command == 0xb0 && it.data1 == 64 } == 1)
        check(current.indexOfFirst { it.command == 0xc0 } < current.indexOfFirst { it.isNoteOn })
        ed.deleteNote(first)
        val copied = ed.pasteNotes(listOf(first), b, 22)
        check(copied.single().startTick == 22L && copied.single().trackId == b)
        check(ed.undo() && ed.project.notes().isEmpty())
    }
    private fun conductor() {
        val ed = MidiEditor(MidiProject.blank("Conductor"))
        val a = ed.project.tracks[0].id
        val b = ed.addTrack("Track B", 1, 41)
        ed.setTempo(b, 25, 83.0)
        ed.setTimeSignature(b, 17, 7, 3)
        ed.insertNote(b, 1, 53, 0, 40, 52)
        ed.moveTrack(b, 0)
        val source = ed.project
        val file = MidiCodec.write(source)
        val round = MidiCodec.read(file)
        check(round.tracks.size == 2 && round.tracks[0].name == "Track B")
        check(round.tempoEvents().all { it.trackId == round.tracks[0].id })
        check(round.timeSignatureEvents().all { it.trackId == round.tracks[0].id })
        check(round.tempoEvents().map { it.tick to it.microsecondsPerQuarter } ==
            source.tempoEvents().map { it.tick to it.microsecondsPerQuarter })
        check(round.notes().single().channel == 1 && round.notes().single().trackId == round.tracks[0].id)
        check(MidiSystem.getMidiFileFormat(ByteArrayInputStream(file)).type == 1)
        check(source.tracks[1].id == a) // export normalization never mutates the live project
        check(messages(round) == messages(MidiCodec.read(MidiCodec.write(round))))
    }
    private fun denseSeek() {
        val src = MidiProject.blank("Dense")
        val t = src.tracks[0]
        val events = t.events.toMutableList()
        for (i in 1..20_000) {
            events.add(MidiEvent(i.toLong(), (100 + i).toLong(), MidiMessage.Channel(0xb0, 7, i % 128)))
        }
        events.add(MidiEvent(20_001, 30001, MidiMessage.Channel(0xb0, 0, 4)))
        events.add(MidiEvent(20_002, 30002, MidiMessage.Channel(0xb0, 32, 5)))
        events.add(MidiEvent(20_003, 30003, MidiMessage.Channel(0xc0, 41)))
        events.add(MidiEvent(20_004, 30004, MidiMessage.Channel(0xb0, 0, 6)))
        val p = src.copy(tracks = listOf(t.copy(events = events)))
        val setup = p.seekMessages(20_005)
        check(setup.size < 20)
        val relevant = setup.filter { it.command == 0xc0 || (it.command == 0xb0 && it.data1 in listOf(0, 32)) }
        check(relevant.map { it.command to (if (it.command == 0xc0) it.data1 else it.data2) } ==
            listOf(0xb0 to 4, 0xb0 to 5, 0xc0 to 41, 0xb0 to 6))
        check(setup.last { it.command == 0xb0 && it.data1 == 7 }.data2 == 20_000 % 128)
    }

}
