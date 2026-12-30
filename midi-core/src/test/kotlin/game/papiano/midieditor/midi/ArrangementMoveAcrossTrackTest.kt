package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

/** Check exported messages using the independent JDK SMF reader, not our projection. */
class ArrangementMoveAcrossTrackTest {
    private data class Wire(val track:Int,val tick:Long,val status:Int,val a:Int,val b:Int)
    private fun wire(p:MidiProject):List<Wire> =
        MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(p))).tracks.flatMapIndexed { track,t ->
            (0 until t.size()).mapNotNull { i ->
                val e=t[i]; val m=e.message as? ShortMessage ?: return@mapNotNull null
                Wire(track,e.tick,m.status,m.data1,m.data2)
            }
        }
    @Test fun moveAcrossChannelsMovesNotesAndPreservesSharedControllersAndUndo() {
        val e=MidiEditor(MidiProject.blank("Transfer"));val a=e.project.tracks.first().id
        val b=e.addTrack("Receiver",3,41)
        val clip=e.createClip(a,0,1920)
        e.insertNote(a,0,60,240,480,81)
        e.setControl(a,0,250,64,92);e.setControl(a,0,1900,64,0)
        e.createClip(b,0,960);e.insertNote(b,3,44,320,400,71)
        e.setControl(b,3,33,64,123);e.setControl(b,3,66,64,0)
        val source=e.project
        val ed=MidiEditor(source)
        ed.moveClipToTrack(a,clip,b,3840)
        val dst=ed.project
        assertTrue(dst.clipsForTrack(a).isEmpty())
        assertEquals(listOf(0L to 960L,3840L to 5760L),dst.clipsForTrack(b).map{it.startTick to it.endTick})
        val before=wire(source);val after=wire(dst)
        fun setup(rows:List<Wire>)=rows.filter{it.status and 0xf0 in listOf(0xb0,0xc0)}
        assertEquals("CC64, program and bank must stay at their source track, time and channel",setup(before),setup(after))
        val newPair=after.filter{it.a==60 && (it.status and 0xf0 in listOf(0x90,0x80))}
        assertEquals(listOf(4080L,4320L),newPair.map{it.tick})
        assertEquals(listOf(0x93,0x83),newPair.map{it.status})
        assertEquals(81,newPair.first().b)
        assertEquals(after.single{it.status==0x93&&it.a==44}.track,newPair.first().track)
        assertTrue(ed.undo());assertSame(source,ed.project);assertFalse(ed.canUndo)
        assertTrue(ed.redo());assertSame(dst,ed.project)
    }

    @Test fun movingTrimmedClipDoesNotPermanentlyBakeItsWindow() {
        val e=MidiEditor(MidiProject.blank("Non destructive"))
        val a=e.project.tracks.first().id;val b=e.addTrack("Receiver",2)
        val clip=e.createClip(a,0,1920)
        e.insertNote(a,0,67,340,1800,80)
        e.resizeClip(a,clip,0,800)
        val moved=e.moveClipToTrack(a,clip,b,3840)
        fun times()=wire(e.project).filter{it.a==67 && (it.status and 0xf0 in listOf(0x90,0x80))}.map{it.tick}
        assertEquals(listOf(4180L,4640L),times())
        e.resizeClip(b,moved,3840,5760)
        assertEquals("Extension restores the source release",listOf(4180L,5640L),times())
    }

    @Test fun overlapRejectsWithoutDeletingSourceOrAddingUndo() {
        val e=MidiEditor(MidiProject.blank("Reject collision"))
        val a=e.project.tracks.first().id;val b=e.addTrack("Other",1)
        val c=e.createClip(a,0,1920);e.insertNote(a,0,60,10,700,96)
        e.createClip(b,0,1920)
        val ed=MidiEditor(e.project)
        assertTrue(runCatching{ed.moveClipToTrack(a,c,b,960)}.isFailure)
        assertSame(e.project,ed.project);assertFalse(ed.canUndo)
    }
}
