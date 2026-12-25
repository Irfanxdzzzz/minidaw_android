package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import java.util.ArrayDeque
import javax.sound.midi.MetaMessage
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import javax.sound.midi.SysexMessage
import org.junit.Assert.*
import org.junit.Test

/** Imported MIDI and .mid export, independently decoded by the JDK, not the production parser. */
class ArrangementExportContractTest {
    private data class Span(val key: Int, val start: Long, val end: Long, val velocity: Int)
    private fun raw(bytes: ByteArray) = MidiSystem.getSequence(ByteArrayInputStream(bytes))
    private fun spans(bytes: ByteArray): List<Span> {
        val result = mutableListOf<Span>()
        val pending = mutableMapOf<Pair<Int,Int>, ArrayDeque<Pair<Long,Int>>>()
        for (track in raw(bytes).tracks) for (i in 0 until track.size()) {
            val e = track[i]
            val m = e.message as? ShortMessage ?: continue
            val key = m.channel to m.data1
            if (m.command == 0x90 && m.data2 != 0)
                pending.getOrPut(key) { ArrayDeque() }.addLast(e.tick to m.data2)
            else if (m.command == 0x80 || m.command == 0x90) {
                val queued = pending[key]
                assertTrue("orphan note-off $m", queued?.isNotEmpty() == true)
                val (start, v) = checkNotNull(queued).removeFirst()
                result.add(Span(m.data1, start, e.tick, v))
            }
        }
        assertTrue("stuck notes after export", pending.values.all { it.isEmpty() })
        return result.sortedWith(compareBy<Span> { it.key }.thenBy { it.start })
    }
    private fun otherEvents(bytes: ByteArray): List<String> {
        val output=mutableListOf<String>()
        for ((index,t) in raw(bytes).tracks.withIndex()) for (i in 0 until t.size()) {
            val e=t[i]; val m=e.message
            if (m is ShortMessage && m.command in listOf(0x80,0x90)) continue
            if (m is MetaMessage && m.type==0x2f) continue
            output.add("$index:${e.tick}:${m.message.joinToString { (it.toInt() and 255).toString() }}")
        }
        return output
    }
    private fun source(): MidiProject {
        val events = buildList {
            var id=0L
            fun e(t:Long,m:MidiMessage) { add(MidiEvent(t,id++,m)) }
            fun n(key:Int,a:Long,b:Long,v:Int) {
                e(a,MidiMessage.Channel(0x94,key,v)); e(b,MidiMessage.Channel(0x84,key,37))
            }
            e(0,MidiMessage.Meta(3,listOf(84)))
            e(0,MidiMessage.Meta(0x51,listOf(7,161,32)))
            e(0,MidiMessage.Channel(0xb4,0,1));e(0,MidiMessage.Channel(0xc4,44))
            e(0,MidiMessage.Channel(0xb4,7,91))
            e(352,MidiMessage.SysEx(0xf0,listOf(0x7d,1,0xf7)))
            e(360,MidiMessage.Channel(0xb4,64,90))
            e(435,MidiMessage.Meta(6,listOf(65)))
            n(57,120,780,80) // crosses the split without another attack until fragments separate
            n(61,380,480,91) // exclusive end exactly on split
            n(65,480,520,103) // inclusive start exactly on split
            n(69,862,920,115)
            e(700,MidiMessage.Meta(0x51,listOf(6,26,128)))
            e(800,MidiMessage.Channel(0xb4,64,0))
        }
        return MidiProject("Arrangement contract",480,listOf(MidiTrack(7,"Source",events)))
    }

    @Test fun splitMoveTrimRestoreAndUndoMatchRealMidOutput() {
        val initial = source()
        val track = initial.tracks.single().id
        val editor = MidiEditor(initial)
        val before = MidiCodec.write(initial)
        val base = initial.clipsForTrack(track).single()
        val cut=480L
        editor.splitClip(track,base.id,cut)
        val split = editor.project
        val halves = split.clipsForTrack(track).sortedBy { it.startTick }
        assertEquals(2,halves.size)
        assertEquals(cut,halves[0].endTick);assertEquals(cut,halves[1].startTick)
        assertEquals(spans(before),spans(MidiCodec.write(split)))
        assertEquals(otherEvents(before),otherEvents(MidiCodec.write(split)))
        editor.moveClip(track,halves[1].id,1480L)
        val moved = editor.project
        val rendered = MidiCodec.write(moved)
        assertEquals(listOf(Span(57,120,480,80),Span(57,1480,1780,80),Span(61,380,480,91),
            Span(65,1480,1520,103),Span(69,1862,1920,115)),spans(rendered))
        assertEquals(otherEvents(before),otherEvents(rendered))
        assertEquals(spans(rendered),spans(MidiCodec.write(moved.playbackView())))
        val right = moved.clipsForTrack(track).single { it.id == halves[1].id }
        val snapshot = editor.project
        assertThrows(IllegalArgumentException::class.java) {
            editor.moveClip(track,right.id,cut-1)
        }
        assertSame(snapshot, editor.project)
        editor.resizeClip(track,right.id,1510L,right.endTick)
        val shortened=spans(MidiCodec.write(editor.project))
        assertTrue(shortened.contains(Span(57,1510,1780,80)))
        assertTrue(shortened.contains(Span(65,1510,1520,103)))
        editor.resizeClip(track,right.id,right.startTick,right.endTick)
        assertEquals(spans(rendered),spans(MidiCodec.write(editor.project)))
        assertEquals(otherEvents(before),otherEvents(MidiCodec.write(editor.project)))
        repeat(4) { assertTrue(editor.undo()) }
        assertArrayEquals(before,MidiCodec.write(editor.project))
        repeat(4) { assertTrue(editor.redo()) }
        assertArrayEquals(rendered,MidiCodec.write(editor.project))
    }
}
