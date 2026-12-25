package game.papiano.midieditor.midi

import org.junit.Assert.*
import org.junit.Test

class FrameTransformTest {
    @Test fun moveResizeAndUndoRetainNoteIdentityVelocityAndPedal() {
        val editor = MidiEditor(MidiProject.blank("Frame test"))
        val a = editor.insertNote(0, 0, 42, 100, 125, 43)
        val b = editor.insertNote(0, 0, 55, 102, 142, 107)
        editor.setChannelControl(0, 0, 99, 64, 96)
        val ids = setOf(a.onEventId, b.onEventId)
        val before = editor.project
        editor.transformFrame(ids, 50, 3, false)
        assertEquals(a.copy(startTick=150,endTick=175,key=45),editor.project.noteIndex.byId(a.onEventId))
        assertEquals(b.copy(startTick=152,endTick=192,key=58),editor.project.noteIndex.byId(b.onEventId))
        assertEquals(96,editor.project.controlIndex.valueAt(0,64,151))
        editor.transformFrame(ids, -100, 0, true)
        assertEquals(151L,editor.project.noteIndex.byId(a.onEventId)!!.endTick)
        assertEquals(153L,editor.project.noteIndex.byId(b.onEventId)!!.endTick)
        editor.setFrameLength(ids, 38)
        assertEquals(188L,editor.project.noteIndex.byId(a.onEventId)!!.endTick)
        assertEquals(190L,editor.project.noteIndex.byId(b.onEventId)!!.endTick)
        assertEquals(listOf(43,107),MidiCodec.read(MidiCodec.write(editor.project)).notes().map{it.velocity})
        repeat(3){assertTrue(editor.undo())}
        assertSame(before,editor.project)
    }

    @Test fun ambiguousResizeRejectedAtomically() {
        val editor = MidiEditor(MidiProject.blank("Repeated pitch"))
        val n = editor.insertNote(0,0,60,0,10,55)
        editor.insertNote(0,0,60,15,30,65)
        val previous=editor.project
        assertThrows(IllegalArgumentException::class.java){ editor.transformFrame(setOf(n.onEventId),40,0,true) }
        assertSame(previous,editor.project)
        assertThrows(IllegalArgumentException::class.java){ editor.transformFrame(setOf(n.onEventId),-1000,0,false) }
        assertSame(previous,editor.project)
    }

    @Test fun indexedTouchIncludesCarryNotesButVelocityNeverPicksSustainedTail() {
        val editor = MidiEditor(MidiProject.blank("Hit test"))
        val a=editor.insertNote(0,0,59,0,1200,64)
        val b=editor.insertNote(0,0,62,320,410,73)
        val i=editor.project.noteIndex
        assertEquals(a,i.hitNote(0,500,505,59))
        assertNull(i.nearestOnset(0,500,4))
        assertEquals(b,i.nearestOnset(0,324,4))
        assertNull(i.hitNote(0,410,413,62))
        assertEquals(2,i.size)
        val prefix=MidiTrack(9,"", listOf(MidiEvent(0,100,MidiMessage.Meta(0x20,listOf(11)))))
        assertEquals(listOf(11),prefix.channelNumbers)
        assertFalse(prefix.hasChannelEvents)
        val multi=MidiTrack(9,"",prefix.events + listOf(MidiEvent(0,101,MidiMessage.Channel(0xb4,7,100)), MidiEvent(0,102,MidiMessage.Channel(0xc2,9))))
        assertEquals(listOf(2,4),multi.channelNumbers)
        assertTrue(multi.hasChannelEvents)
    }
}
