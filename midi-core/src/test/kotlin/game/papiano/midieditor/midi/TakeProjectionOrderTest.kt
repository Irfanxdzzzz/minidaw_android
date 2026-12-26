package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

class TakeProjectionOrderTest {
    private fun cc(p:MidiProject):List<Pair<Long,Int>> {
        val seq=MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(p)))
        return seq.tracks.flatMap { t->(0 until t.size()).mapNotNull{ i->
            val e=t[i];val m=e.message as? ShortMessage
            if(m?.command==0xb0 && m.channel==0 && m.data1==64)e.tick to m.data2 else null
        }}.sortedBy{it.first}
    }
    @Test fun resetOrderAtTakeOnsetControlsWhetherATrimNeedsRelease() {
        val e=MidiEditor(MidiProject.blank("Reset order"))
        val backing=e.project.tracks.single().id
        e.setControl(backing,0,100,121,0)
        val take=checkNotNull(e.commitChannelTake(0,0,480,emptyList(),listOf(
            RecordedControl(backing,0,100,64,99),RecordedControl(backing,0,460,64,0))))
        e.resizeClip(take,0,0,240)
        // Reset on lower row then pedal-on. The trim must release.
        assertEquals(listOf(100L to 99,240L to 0),cc(e.project))
        e.moveTrack(take,0)
        // Pedal-on then reset. No second release at the trim boundary.
        assertEquals(listOf(100L to 99),cc(e.project))
    }
    @Test fun independentBackingHoldIsNotCutByTakeTrimBoundary() {
        val e=MidiEditor(MidiProject.blank("Two gestures"))
        val t=e.project.tracks.single().id
        e.setControl(t,0,150,64,104)
        e.setControl(t,0,500,64,17)
        val take=e.commitChannelTake(0,0,480,emptyList(),listOf(
            RecordedControl(t,0,100,64,99),RecordedControl(t,0,420,64,0)))!!
        e.resizeClip(take,0,0,240)
        assertEquals(listOf(100L to 99,150L to 104,500L to 17),cc(e.project))
        e.moveClip(take,0,200)
        // Backing was held, take wins at 300, only its synthetic trim tail restores backing.
        assertEquals(listOf(150L to 104,300L to 99,440L to 104,500L to 17),cc(e.project))
    }
    @Test fun exportedPedalOnlyTakeCanBeReopenedAndMovedIncludingItsExactEndRelease() {
        val e=MidiEditor(MidiProject.blank("Public reopen"));val t=e.project.tracks.single().id
        e.commitChannelTake(0,50,400,emptyList(),listOf(RecordedControl(t,0,100,64,98),RecordedControl(t,0,400,64,0)))
        val again=MidiEditor(MidiCodec.read(MidiCodec.write(e.project),"Round trip"))
        val take=again.project.tracks.single{again.project.isRecordedTake(it.id)}.id
        val c=again.project.clipsForTrack(take).single();assertEquals(100L,c.startTick)
        again.moveClip(take,c.id,300)
        assertEquals(listOf(300L to 98,600L to 0),cc(again.project))
    }
    @Test fun pasteAtArrangementCursorUsesTheTargetRowsOwnOffsetAndParksNotesInGaps() {
        val e=MidiEditor(MidiProject.blank("Paste"));val t=e.project.tracks.single().id
        e.createClip(t,0,480);val n=e.insertNote(t,0,60,10,50,88)
        val copied=MidiClipboard.capture(e.project,setOf(n.onEventId))
        e.moveClip(t,0,1920)
        val result=e.pasteFrame(copied,t,2040,66,timeline=true).single()
        assertEquals(120L,result.startTick)
        assertEquals(2040L,e.project.playbackView().notes().single{it.key==66}.startTick)
        val before=e.project
        val parked=e.pasteFrame(copied,t,2500,67,timeline=true).single()
        assertEquals(580L,parked.startTick)
        assertTrue(e.project.visibleParts(parked).isEmpty())
        assertArrayEquals(MidiCodec.write(before),MidiCodec.write(e.project))
        e.resizeClip(t,0,1920,2550)
        assertEquals(2500L,e.project.playbackView().notes().single{it.key==67}.startTick)
        assertTrue(e.undo());assertTrue(e.undo());assertSame(before,e.project)
    }
    @Test fun arrangementCopyPreservesRelativeAudibleTimeAndClippedReleaseAcrossRows() {
        val e=MidiEditor(MidiProject.blank("Two offsets"));val a=e.project.tracks.single().id
        val b=e.addChannelTrack("Bass",0)
        e.createClip(a,0,1920);e.createClip(b,0,1920)
        val first=e.insertNote(a,0,62,960,1100,85);val second=e.insertNote(b,0,70,960,1400,105)
        e.resizeClip(b,0,0,1200);e.moveClip(a,0,3840);e.moveClip(b,0,5760)
        val frame=MidiClipboard.capture(e.project,setOf(first.onEventId,second.onEventId),timeline=true)
        assertEquals(4800L,frame.originTick);assertEquals(2160L,frame.durationTicks)
        val destA=e.addChannelTrack("Copy A",0);val destB=e.addChannelTrack("Copy B",0)
        e.createClip(destA,0,480);e.createClip(destB,0,480);e.moveClip(destB,0,1920)
        e.pasteFrame(frame,destA,0,timeline=true)
        val actual=e.project.playbackView().notes().filter{it.trackId in setOf(destA,destB)}
        assertEquals(listOf(0L to 140L,1920L to 2160L),actual.sortedBy{it.startTick}.map{it.startTick to it.endTick})
    }
    @Test fun arrangementCopyIncludesBothAudiblePartsNotDuplicatedAtAnUntouchedSplit() {
        val e=MidiEditor(MidiProject.blank("Split"));val t=e.project.tracks.single().id
        e.createClip(t,0,960);val n=e.insertNote(t,0,64,120,600,95)
        e.splitClip(t,0,480)
        assertEquals(1,MidiClipboard.capture(e.project,setOf(n.onEventId),timeline=true).size)
        e.moveClip(t,1,960)
        val clip=MidiClipboard.capture(e.project,setOf(n.onEventId),timeline=true)
        assertEquals(2,clip.size);assertEquals(960L,clip.durationTicks)
    }
}
