package game.papiano.midieditor

import game.papiano.midieditor.midi.*
import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IndependentArrangementClipboardTest {
    @get:Rule val temp=TemporaryFolder()
    private data class Note(val track:Int,val key:Int,val velocity:Int,val start:Long,val end:Long)
    private fun exported(project:MidiProject):List<Note> {
        val seq=MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(project)))
        return seq.tracks.flatMapIndexed{trackId,row->
            val active=mutableMapOf<Pair<Int,Int>,Pair<Long,Int>>()
            val notes=mutableListOf<Note>()
            for(i in 0 until row.size()){
                val e=row[i]; val m=e.message as? ShortMessage ?:continue
                val id=m.channel to m.data1
                if(m.command==0x90&&m.data2>0) {
                    assertNull("Overlapping duplicate attack",active.put(id,e.tick to m.data2))
                } else if(m.command==0x80 || m.command==0x90 && m.data2==0) {
                    val n=checkNotNull(active.remove(id)){"Orphan note-off"}
                    notes+=Note(trackId,m.data1,n.second,n.first,e.tick)
                }
            }
            assertTrue("Missing note-off",active.isEmpty())
            notes
        }.sortedWith(compareBy<Note>{it.start}.thenBy{it.track})
    }

    @Test fun copyAndPasteUsesVisibleTrimmedTimingAcrossTracksWithDifferentOffsets() {
        val ed=MidiEditor(MidiProject.blank("Visible arrangement copy"))
        val a=ed.project.tracks.first().id
        val b=ed.addChannelTrack("Upper",0)
        val n1=ed.insertNote(a,0,60,100,160,86)
        val n2=ed.insertNote(b,0,69,130,200,103)
        ed.moveClip(a,0,1000)
        ed.moveClip(b,0,2200)
        // Audible first note is shortened: copying raw source would retain the hidden 20 ticks.
        ed.resizeClip(a,0,1020,1060)
        // Explicit target clips differ in timeline start and in their source offset.
        val destA=ed.createClip(a,8000,8300)
        val destB=ed.createClip(b,9500,9850)
        ed.moveClip(a,destA,3950)
        ed.moveClip(b,destB,5100)
        val before=ed.project
        val originals=exported(before)
        assertEquals(listOf(Note(0,60,86,1020L,1060L),Note(1,69,103,2200L,2270L)),originals)
        val clip=MidiClipboard.capture(before,setOf(n1.onEventId,n2.onEventId),timeline=true)
        assertEquals(1020L,clip.originTick)
        assertEquals(1250L,clip.durationTicks)
        val added=ed.pasteFrame(clip,a,4000,timeline=true)
        assertEquals(2,added.size)
        val expected=originals+listOf(Note(0,60,86,4000,4040),Note(1,69,103,5180,5250))
        assertEquals(expected,exported(ed.project))
        val store=ProjectStore(temp.newFolder())
        val id=store.create(ed.project).id
        assertEquals(expected,exported(store.open(id).project))
        assertTrue(ed.undo());assertSame(before,ed.project)
        assertEquals(originals,exported(ed.project))
    }
}
