package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

/** Reproduce actual frozen-candidate defects, with independent SMF inspection. */
class ProductionDominoRegressionTest {
    private data class VoiceEvent(val tick:Long,val status:Int,val key:Int,val value:Int)
    private fun decode(p:MidiProject):List<VoiceEvent> =
        MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(p))).tracks.flatMap { t->
            (0 until t.size()).mapNotNull{i->val e=t[i];(e.message as? ShortMessage)?.let{m->VoiceEvent(e.tick,m.status,m.data1,m.data2)}}
        }
    private fun assertRejected(e:MidiEditor,action:()->Unit) {
        val before=e.project
        val bytes=MidiCodec.write(before)
        assertThrows(IllegalArgumentException::class.java,action)
        assertSame(before,e.project)
        assertArrayEquals(bytes,MidiCodec.write(e.project))
    }

    @Test fun explicitClipEnforcesBoundsEvenForWholeTrackEditor() {
        val e=MidiEditor(MidiProject.blank("Range"))
        val tid=e.project.tracks.single().id
        e.createClip(tid,114,300)
        val old=e.insertNote(tid,0,64,120,150,82)
        assertRejected(e){e.updateNote(old,startTick=330,endTick=360)}
        assertRejected(e){e.transformFrame(setOf(old.onEventId),210,0,false)}
        assertRejected(e){e.insertNote(tid,0,66,300,320,72)}
        assertRejected(e){e.insertNote(tid,0,66,290,301,72)}
        assertRejected(e){e.snapFrame(setOf(old.onEventId),2400)}
        assertEquals(listOf(VoiceEvent(120,0x90,64,82),VoiceEvent(150,0x80,64,0)),
            decode(e.project).filter{it.status ushr 4 in 8..9})
    }
    @Test fun rejectedNestedSamePitchNotesNeverChangeOriginalPairing() {
        val e=MidiEditor(MidiProject.blank("Pairing"))
        val track=e.project.tracks.single().id
        val original=e.insertNote(track,0,60,120,420,100)
        assertRejected(e){e.insertNote(track,0,60,200,300,80)}
        assertRejected(e){e.editNotes(listOf(original)){it.copy(startTick=300,endTick=200)}}
        assertRejected(e){e.pasteNotes(listOf(original.copy(startTick=200,endTick=300)),track,0)}
        val tail=e.insertNote(track,0,60,420,600,91)
        val events=decode(e.project).filter{it.status ushr 4 in 8..9}
        assertEquals(listOf(VoiceEvent(120,0x90,60,100),VoiceEvent(420,0x80,60,0),
            VoiceEvent(420,0x90,60,91),VoiceEvent(600,0x80,60,0)),events)
        val reparsed=MidiCodec.read(MidiCodec.write(e.project),"Reopened")
        assertEquals(listOf(original.startTick to original.endTick,tail.startTick to tail.endTick),
            reparsed.notes().map{it.startTick to it.endTick})
    }
    @Test fun movingClipToAdjacencyOrdersOffBeforeExistingOn() {
        val e=MidiEditor(MidiProject.blank("Join"))
        val track=e.project.tracks.single().id
        e.insertNote(track,0,60,100,200,80)
        e.insertNote(track,0,60,400,500,90)
        val initial=e.project.clipsForTrack(track).single()
        e.splitClip(track,initial.id,200)
        val second=e.project.clipsForTrack(track).last()
        e.resizeClip(track,second.id,400,500)
        e.moveClip(track,second.id,200)
        val events=decode(e.project).filter{it.status ushr 4 in 8..9}
        assertEquals(listOf(VoiceEvent(100,0x90,60,80),VoiceEvent(200,0x80,60,0),
            VoiceEvent(200,0x90,60,90),VoiceEvent(300,0x80,60,0)),events)
        assertEquals(listOf(100L to 200L,200L to 300L),
            MidiCodec.read(MidiCodec.write(e.project),"Parsed").notes().map{it.startTick to it.endTick})
    }
    @Test fun exactPedalCollisionCommitsTakeAndOneUndoRestoresOldPedal() {
        val e=MidiEditor(MidiProject.blank("Pedal Collision"))
        val t=e.project.tracks.single().id
        e.setChannelControl(t,0,120,64,93)
        val before=e.project
        val take=checkNotNull(e.commitChannelTake(0,100,500,
            listOf(NewMidiNote(t,0,70,130,170,91)),
            listOf(RecordedControl(t,0,120,64,127),RecordedControl(t,0,220,64,0))))
        val events=decode(e.project)
        assertEquals(listOf(VoiceEvent(120,0xb0,64,127),VoiceEvent(220,0xb0,64,0)),
            events.filter{it.status==0xb0&&it.key==64})
        assertEquals(listOf(VoiceEvent(130,0x90,70,91),VoiceEvent(170,0x80,70,0)),events.filter{it.status ushr 4 in 8..9})
        assertNull(e.project.sustainChannelForTrack(take))
        assertTrue(e.undo());assertSame(before,e.project)
        assertTrue(e.redo());assertEquals(events,decode(e.project))
        val controllerOnly=checkNotNull(e.commitChannelTake(0,550,650,emptyList(),listOf(RecordedControl(t,0,599,64,115))))
        assertNull("controller-only take is not the channel's unique Sustain Pedal row",e.project.sustainChannelForTrack(controllerOnly))
        val pedal=e.ensureSustainTrack(0)
        assertNotEquals(controllerOnly,pedal)
        assertEquals(pedal,e.ensureSustainTrack(0))
        assertEquals(0,e.project.sustainChannelForTrack(pedal))
    }
    @Test fun unsupportedClipRangesRejectedBeforeSavingAnything() {
        val e=MidiEditor(MidiProject.blank("Length"))
        val track=e.project.tracks.single().id
        val max=0x0fffffffL
        assertRejected(e){e.createClip(track,0,max+1)}
        val id=e.createClip(track,0,480)
        assertRejected(e){e.resizeClip(track,id,0,max+1)}
        assertRejected(e){e.moveClip(track,id,max)}
        assertRejected(e){e.insertNote(track,0,60,470,481,90)}
        assertEquals(480L,MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(e.project))).tickLength)
    }
    @Test fun newChannelProgramAndSharedSiblingRetainExactIndependentExport() {
        val e=MidiEditor(MidiProject.blank("Two instruments"))
        val first=e.project.tracks.single()
        val before=e.project
        val viola=e.addTrack("Viola",1,41)
        val sibling=e.addChannelTrack("Viola second voice",1)
        e.insertNote(first.id,0,65,80,130,91)
        e.insertNote(viola,1,67,150,250,83)
        e.insertNote(sibling,1,71,280,400,110)
        assertEquals(0,e.project.channelStateAt(0,0).program)
        assertEquals(41,e.project.channelStateAt(1,0).program)
        val pc=decode(e.project).filter { it.status ushr 4==12 }
        assertEquals(listOf(VoiceEvent(0,0xc0,0,0),VoiceEvent(0,0xc1,41,0)),pc)
        val reconstructed=MidiCodec.read(MidiCodec.write(e.project))
        assertEquals(0,reconstructed.channelStateAt(0,0).program)
        assertEquals(41,reconstructed.channelStateAt(1,0).program)
        assertEquals(listOf(0,1,1),reconstructed.tracks.map{it.channelNumbers.single()})
        repeat(5){assertTrue(e.undo())}
        assertSame(before,e.project)
    }
}
