package game.papiano.midieditor.midi

import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

class BackingPedalOwnershipTest {
    private val backing=0L
    private fun mixed():MidiEditor {
        val e=MidiEditor(MidiProject.blank("Mixed backing"))
        e.insertNote(backing,0,61,110,200,81)
        e.setControl(backing,0,120,64,98)
        e.setControl(backing,0,190,64,0)
        return MidiEditor(MidiCodec.read(MidiCodec.write(e.project)))
    }
    private fun noteTake(e:MidiEditor):Long {
        val t=e.commitChannelTake(0,480,960,listOf(NewMidiNote(backing,0,62,540,620,80)),emptyList())!!
        e.moveTrack(t,0)
        return t
    }
    private fun wire(p:MidiProject)=MidiSystem.getSequence(MidiCodec.write(p).inputStream()).tracks.flatMapIndexed{row,t->
        (0 until t.size()).mapNotNull{i->val v=t[i];(v.message as? ShortMessage)?.takeIf{it.command==176&&it.channel==0&&it.data1==64}?.let{Triple(row,v.tick,it.data2)}}
    }
    @Test fun deleteMixedBackingLeavesNotesTakesOtherChannelsAndExactUndo(){
        val e=mixed();val other=e.addChannelTrack("Sibling",1)
        e.setControl(other,1,0,64,107);e.setControl(other,1,180,64,0)
        val take=e.commitChannelTake(0,600,960,listOf(NewMidiNote(backing,0,64,640,700,80)),
            listOf(RecordedControl(backing,0,620,64,95),RecordedControl(backing,0,800,64,0)))!!
        val before=e.project;val smf=MidiCodec.write(before)
        e.deleteBackingSustain(0)
        val after=e.project
        assertEquals(before.tracks.map{it.id},after.tracks.map{it.id})
        assertEquals(before.notes(),after.notes())
        assertEquals(before.tracks.single{it.id==take},after.tracks.single{it.id==take})
        assertEquals(before.tracks.single{it.id==other},after.tracks.single{it.id==other})
        assertTrue(after.controlIndex.query(0,64,0,Long.MAX_VALUE).all{it.trackId==take})
        val noBacking=e.project
        assertThrows(IllegalArgumentException::class.java){e.deleteBackingSustain(0)}
        assertSame(noBacking,e.project)
        assertTrue(e.undo());assertSame(before,e.project);assertArrayEquals(smf,MidiCodec.write(e.project))
    }
    @Test fun deleteDedicatedSustainRetainsOriginalPianoAndUndoRestoresClips(){
        val e=MidiEditor(MidiProject.blank("Dedicated"))
        e.insertNote(backing,0,64,20,220,76)
        val lane=e.ensureSustainTrack(0);val clip=e.createClip(lane,0,480)
        e.setClipPedal(lane,clip,30,117);e.setClipPedal(lane,clip,320,0)
        val before=e.project
        e.deleteBackingSustain(0)
        assertNull(e.project.sustainTrackForChannel(0));assertTrue(wire(e.project).isEmpty())
        assertEquals(before.notes(),e.project.notes())
        assertTrue(e.undo());assertSame(before,e.project)
    }
    @Test fun pointAndSpanAtEarlierTakeNotesRemainOnImportedBackingAcrossMoveAndDelete(){
        val e=mixed()
        val t=noteTake(e)
        val original=e.project;val take=original.tracks.first()
        assertTrue(original.isRecordedTake(t));assertFalse(original.hasRecordedPedal(0))
        assertEquals(backing,original.backingPedalTrackId(t,0))
        val id=original.controlIndex.query(0,64,120,120).single().event.id
        e.setBackingPedalPoint(t,0,120,93)
        assertEquals(id,e.project.controlIndex.query(0,64,120,120).single().event.id)
        val before=e.project
        e.insertSustainSpan(t,0,540,620,109,7) // same ticks as both take endpoints
        assertSame(take,e.project.tracks.first());assertEquals(original.notes(),e.project.notes())
        assertEquals(listOf(Triple(1,120L,93),Triple(1,190L,0),Triple(1,540L,109),Triple(1,620L,7)),wire(e.project))
        assertTrue(e.undo());assertSame(before,e.project)
        e.setChannelControl(t,0,540,64,63) // legacy channel setter must be owner-safe too
        assertFalse(e.project.hasRecordedPedal(0));assertSame(take,e.project.tracks.first())
        val expected=listOf(Triple(1,120L,93),Triple(1,190L,0),Triple(1,540L,63))
        assertEquals(expected,wire(e.project))
        e.moveClip(t,e.project.clipsForTrack(t).single().id,1440)
        assertEquals(expected,wire(e.project))
        e.deleteTrack(t);assertEquals(expected.map{it.copy(first=0)},wire(e.project))
        assertEquals(1,e.project.notes().size)
    }
    @Test fun onlyActualPedalOnSameChannelProtectsProjectedEvents(){
        val e=mixed();val t=noteTake(e)
        val other=e.addChannelTrack("Other",3)
        e.commitChannelTake(3,600,950,emptyList(),listOf(RecordedControl(other,3,670,64,105),RecordedControl(other,3,890,64,0)))
        assertFalse(e.project.hasRecordedPedal(0));assertTrue(e.project.hasRecordedPedal(3))
        e.setBackingPedalPoint(t,0,540,63)
        val trueTake=e.commitChannelTake(0,600,960,emptyList(),listOf(RecordedControl(t,0,670,64,75),RecordedControl(t,0,890,64,0)))!!
        e.moveClip(trueTake,e.project.clipsForTrack(trueTake).single().id,1600)
        val a=e.project;val bytes=MidiCodec.write(a)
        assertTrue(a.hasRecordedPedal(0));assertTrue(wire(a).any{it.second==1670L&&it.third==75})
        assertThrows(IllegalArgumentException::class.java){e.setBackingPedalPoint(t,0,540,0)}
        assertThrows(IllegalArgumentException::class.java){e.insertSustainSpan(t,0,210,300)}
        assertSame(a,e.project);assertArrayEquals(bytes,MidiCodec.write(e.project))
    }
    @Test fun deletingOnlyBackingCreatesIndependentPedalLaneAndAmbiguousDuplicatesStillReject(){
        val e=mixed();val t=noteTake(e)
        val previous=e.project;val expected=wire(previous).map{it.second to it.third}
        e.deleteTrack(backing);val solo=e.project
        val lane=solo.backingPedalTrackId(t,0)
        assertNotNull(lane);assertNotEquals(t,lane);assertFalse(solo.isRecordedTake(lane!!))
        assertNull(solo.tracks.firstOrNull{it.id==backing})
        assertEquals(expected,wire(solo).map{it.second to it.third})
        e.setBackingPedalPoint(t,0,540,105);assertFalse(e.project.hasRecordedPedal(0))
        assertTrue(e.undo());assertSame(solo,e.project)
        assertTrue(e.undo());assertSame(previous,e.project)
        val duplicate=MidiEditor(MidiProject("Raw",480,listOf(MidiTrack(4,"Raw",listOf(
            MidiEvent(32,11,MidiMessage.Channel(0xb0,64,49)),MidiEvent(32,12,MidiMessage.Channel(0xb0,64,88)))))))
        val raw=duplicate.project;assertThrows(IllegalArgumentException::class.java){duplicate.setBackingPedalPoint(4,0,32,23)}
        assertSame(raw,duplicate.project);assertFalse(duplicate.canUndo)
        assertEquals(listOf(Triple(0,32L,49),Triple(0,32L,88)),wire(raw))
    }
}
