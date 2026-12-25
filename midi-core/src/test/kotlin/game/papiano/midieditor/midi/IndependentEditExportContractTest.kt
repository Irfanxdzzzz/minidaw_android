package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

class IndependentEditExportContractTest {
    private data class Raw(val track: Int, val tick: Long, val status: Int, val first: Int, val second: Int)
    private fun voice(bytes: ByteArray): List<Raw> {
        val seq = MidiSystem.getSequence(ByteArrayInputStream(bytes))
        return buildList {
            seq.tracks.forEachIndexed { trackNo, track ->
                repeat(track.size()) { i ->
                    val event = track[i]
                    val msg = event.message as? ShortMessage
                    if (msg != null) add(Raw(trackNo, event.tick, msg.status, msg.data1, msg.data2))
                }
            }
        }
    }

    @Test fun denseSelectionEditsOnlyChosenNotesAcrossBothTracks() {
        // 32,768 notes, a single 16,384-note selection. Original synthetic timing stress fixture.
        val tracks = List(2) { ch ->
            val events = buildList {
                repeat(16_384) { i ->
                    val id = (ch * 16_384L + i) * 2
                    val tick = i * 48L
                    add(MidiEvent(tick, id, MidiMessage.Channel(0x90 + ch, 50 + i % 8, 80 + i % 40)))
                    add(MidiEvent(tick + 12, id + 1, MidiMessage.Channel(0x80 + ch, 50 + i % 8, 17)))
                }
            }
            MidiTrack(ch.toLong(), "Timing", events)
        }
        val source = MidiProject("Selection stress", 480, tracks)
        val ids = source.notes().filter { it.onEventId % 4 == 0L }.mapTo(linkedSetOf()) { it.onEventId }
        assertEquals(16_384, ids.size)
        val editor = MidiEditor(source)
        val before = voice(MidiCodec.write(source))
        editor.transformFrame(ids, 2L, 1, false)
        editor.setFrameLength(ids, 16L)
        val after = voice(MidiCodec.write(editor.project))
        assertEquals(before.size, after.size)
        before.zip(after).forEach { (was, now) ->
            val isOn = was.status and 0xf0 == 0x90
            val i = (was.tick / 48).toInt()
            assertEquals(if (i % 2 == 0) was.copy(tick = was.tick + if (isOn) 2 else 6,
                first = was.first + 1) else was, now)
        }
        repeat(2) { assertTrue(editor.undo()) }
        assertSame(source, editor.project)
    }

    @Test fun noteInspectorCannotSilentlyReassignAnotherNotesRelease() {
        val editor = MidiEditor(MidiProject.blank("No swapped note-offs"))
        val first = editor.insertNote(0, 1, 61, 0L, 10L, 88)
        editor.insertNote(0, 1, 61, 15L, 30L, 97)
        val before = editor.project
        val beforeData = MidiCodec.write(before)
        assertThrows(IllegalArgumentException::class.java) { editor.updateNote(first, endTick = 50L) }
        assertSame(before, editor.project)
        assertArrayEquals(beforeData, MidiCodec.write(editor.project))
    }

    @Test fun frameMoveAndResizePreserveRemoteOffTrackReleaseVelocityPedalAndProgramInExport() {
        val source = MidiProject("Two tracks sharing channel 4", 480, listOf(
            MidiTrack(3, "Left", listOf(
                MidiEvent(0, 1, MidiMessage.Channel(0xc3, 41)),
                MidiEvent(4, 2, MidiMessage.Channel(0xb3, 64, 93)),
                MidiEvent(14, 3, MidiMessage.Channel(0x93, 51, 103))
            )),
            MidiTrack(8, "Right", listOf(
                MidiEvent(10, 4, MidiMessage.Channel(0xb3, 7, 89)),
                MidiEvent(34, 5, MidiMessage.Channel(0x83, 51, 39)),
                MidiEvent(70, 6, MidiMessage.Channel(0xb3, 64, 0))
            ))
        ))
        val editor = MidiEditor(source)
        val n = source.notes().single()
        assertEquals(8L, n.offTrackId)
        val ids = setOf(n.onEventId)
        val before = MidiCodec.write(source)
        editor.transformFrame(ids, 8L, 1, false)
        editor.setFrameLength(ids, 29L)
        val actual = MidiCodec.write(editor.project)
        assertEquals(listOf(Raw(0,0,0xc3,41,0), Raw(0,4,0xb3,64,93), Raw(0,22,0x93,52,103),
            Raw(1,10,0xb3,7,89), Raw(1,51,0x83,52,39), Raw(1,70,0xb3,64,0)), voice(actual))
        repeat(2) { assertTrue(editor.undo()) }
        assertArrayEquals(before, MidiCodec.write(editor.project))
        repeat(2) { assertTrue(editor.redo()) }
        assertArrayEquals(actual, MidiCodec.write(editor.project))
    }
}
