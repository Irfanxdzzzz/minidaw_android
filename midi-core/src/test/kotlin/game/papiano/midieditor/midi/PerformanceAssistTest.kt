package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

class PerformanceAssistTest {
    private fun keys()=MidiEditor(MidiProject.blank("Synthetic")).apply{
        // Pulse training data, not a melody: identical two-key strikes with voiced levels.
        repeat(5){i->insertNote(0,0,49,i*480L,i*480L+448,77)
            insertNote(0,0,59,i*480L,i*480L+452,90)}
    }
    private fun points(p:MidiProject,ch:Int)=p.controlIndex.query(ch,64,0,Long.MAX_VALUE).map{
        it.event.tick to (it.event.message as MidiMessage.Channel).data2
    }
    @Test fun velocityShapesFlatChordsWithOneUndoAndNoRepeatedGain() {
        val e=keys();val base=e.project;val clip=base.clipsForTrack(0).single()
        assertTrue(e.autoVelocity(0,clip.id,emptySet())>0)
        val changed=e.project
        assertEquals(base.notes().map{it.copy(velocity=1)},changed.notes().map{it.copy(velocity=1)})
        for(pair in changed.notes().groupBy{it.startTick}.values)assertEquals(13,pair.maxOf{it.velocity}-pair.minOf{it.velocity})
        assertTrue(changed.notes().map{it.velocity}.distinct().size>2)
        assertEquals(0,e.autoVelocity(0,clip.id,emptySet()));assertSame(changed,e.project)
        assertTrue(e.undo());assertSame(base,e.project);assertTrue(e.redo());assertSame(changed,e.project)
    }
    @Test fun preserveRecordedDynamicsAndUnselectedNotes(){
        val e=keys();val n=e.project.notes().filter{it.key==59}.first()
        e.updateNote(n,velocity=115)
        val base=e.project;val clip=base.clipsForTrack(0).single()
        assertEquals(0,e.autoVelocity(0,clip.id,emptySet()));assertSame(base,e.project)
        val ids=base.notes().filter{it.key==49}.mapTo(HashSet()){it.onEventId}
        assertTrue(e.autoVelocity(0,clip.id,ids)>0)
        assertEquals(base.notes().filter{it.onEventId !in ids},e.project.notes().filter{it.onEventId !in ids})
    }
    @Test fun phraseBoundariesAndChannelsStayIndependent(){
        val e=MidiEditor(MidiProject.blank("x"))
        for((ch,v) in listOf(0 to 1,3 to 127))for(start in listOf(0L,120,240,8000,8120,8240))
            e.insertNote(0,ch,43,start,start+96,v)
        val c=e.project.clipsForTrack(0).single()
        assertTrue(e.autoVelocity(0,c.id,emptySet())>0)
        for(notes in e.project.notes().groupBy{it.channel}.values){
            val vs=notes.map{it.velocity};assertEquals(vs.take(3),vs.drop(3));assertTrue(vs.all{it in 1..127})
        }
    }
    @Test fun sustainConnectsAcrossTracksAndRoundTripsThroughIndependentSmfReader(){
        val e=MidiEditor(MidiProject.blank("x"))
        val b=e.addChannelTrack("Other hand",0)
        val lane=e.ensureSustainTrack(0)
        e.insertNote(0,0,40,0,440,89); e.insertNote(b,0,54,480,880,67)
        e.insertNote(0,0,40,1920,1930,82); e.insertNote(b,0,54,2400,2600,66)
        e.setControl(b,1,70,64,86);e.setControl(b,1,830,64,16)
        val base=e.project
        assertEquals(1,e.autoSustain(0))
        val actual=points(e.project,0)
        assertEquals(2,actual.size);assertTrue(actual[0].first in 1L..439L)
        assertEquals(127,actual[0].second);assertEquals(480L to 0,actual.last())
        assertEquals(points(base,1),points(e.project,1))
        assertEquals(base.notes(),e.project.notes());assertTrue(e.project.controlIndex.query(0,64,0,4000).all{it.trackId==lane})
        val seq=MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(e.project)))
        val foreign=seq.tracks.flatMap{track->(0 until track.size()).mapNotNull{i->
            val evt=track[i];val m=evt.message as? ShortMessage
            if(m!=null && m.channel==0 && m.command==0xb0 && m.data1==64)evt.tick to m.data2 else null
        }}
        assertEquals(actual,foreign);assertTrue(e.undo());assertSame(base,e.project)
    }
    @Test fun protectsManualHalfPedalAndChangesOfPatchOrController(){
        val e=keys();e.ensureSustainTrack(0);e.setControl(0,0,100,64,41)
        val base=e.project
        assertTrue(runCatching{e.autoSustain(0)}.exceptionOrNull()?.message.orEmpty().contains("Existing pedal"))
        assertSame(base,e.project)
        val bare=MidiEditor(MidiProject.blank("x"))
        bare.insertNote(0,0,41,0,451,88);bare.insertNote(0,0,42,480,700,88);bare.ensureSustainTrack(0)
        bare.setControl(0,0,345,121,0);val clean=bare.project
        assertTrue(runCatching{bare.autoSustain(0)}.isFailure);assertSame(clean,bare.project)
    }
    @Test fun gapsDetachedNotesAndFinalNoteCannotCreateStuckPedal(){
        val e=MidiEditor(MidiProject.blank("x"));e.ensureSustainTrack(0)
        e.insertNote(0,0,46,0,20,78);e.insertNote(0,0,47,80,150,78)
        val base=e.project;assertTrue(runCatching{e.autoSustain(0)}.isFailure);assertSame(base,e.project)
    }
    @Test fun pedalIdsNeverRecycledAcrossUndoAndSiblingPedalUnaffected(){
        val e=keys();e.ensureSustainTrack(0);val owner=e.project.tracks.first().id
        val thrownAway=e.insertNote(owner,0,76,0,480,100)
        assertTrue(e.undo());val baseline=e.project
        assertTrue(e.autoSustain(0)>0)
        assertTrue(e.project.controlIndex.query(0,64,0,Long.MAX_VALUE).all{it.event.id>thrownAway.offEventId})
        val wire=MidiCodec.write(e.project)
        assertTrue(runCatching{e.autoSustain(0)}.isFailure)
        assertArrayEquals(wire,MidiCodec.write(e.project))
        assertTrue(e.undo());assertSame(baseline,e.project)
    }
    @Test fun ambiguousPortsAndPercussionAreProtected(){
        val e=keys();e.ensureSustainTrack(0)
        val t=e.project.tracks.first()
        val port=MidiEvent(0,e.project.maxEventId+1,MidiMessage.Meta(0x21,listOf(3)))
        val otherPort=MidiEditor(e.project.copy(tracks=e.project.tracks.map{if(it.id!=t.id)it else it.copy(events=listOf(port)+it.events)}))
        val unchanged=otherPort.project
        assertTrue(runCatching{otherPort.autoSustain(0)}.exceptionOrNull()?.message.orEmpty().contains("port"))
        assertSame(unchanged,otherPort.project);assertFalse(otherPort.canUndo)
        e.ensureSustainTrack(9);assertTrue(runCatching{e.autoSustain(9)}.exceptionOrNull()?.message.orEmpty().contains("percussion"))
    }
    @Test fun pedalDownUsesTempoMapWithRealTimeBounds(){
        val e=MidiEditor(MidiProject.blank("Tempo"))
        e.ensureSustainTrack(0);e.setTempo(0,960,36.0)
        for(t in listOf(0L,480,960,1440))e.insertNote(0,0,53,t,t+475,91)
        e.autoSustain(0)
        val down=points(e.project,0).filter{it.second>=64}.map{it.first}
        assertEquals(3,down.size)
        val slowAt=down.last()-960
        assertTrue(slowAt>0 && slowAt<down.first())
        assertTrue(e.project.microsAtTick(down.last())-e.project.microsAtTick(960) in 20_000..35_000)
    }
    @Test fun emptyMovedPedalClipTakesOnlyAudibleRange(){
        val e=keys();val lane=e.ensureSustainTrack(0)
        val clip=e.createClip(lane,0,660)
        e.moveClip(lane,clip,480)
        val base=e.project;assertTrue(e.autoSustain(0)>0)
        val pts=points(e.project.playbackView(),0)
        assertTrue(pts.isNotEmpty());assertTrue(pts.all{it.first in 480..1140})
        assertEquals(0,pts.last().second)
        assertEquals(base.clipLayout,e.project.clipLayout)
        assertEquals(base.playbackView().notes(),e.project.playbackView().notes())
    }
}
