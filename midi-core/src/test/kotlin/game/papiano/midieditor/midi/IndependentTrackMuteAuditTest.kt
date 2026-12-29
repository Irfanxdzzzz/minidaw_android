package game.papiano.midieditor.midi

import org.junit.Assert.*
import org.junit.Test

/** Independent audition contract: a mute belongs to the attack's track, not
 * its channel. The project and exported SMF must never remember audition state. */
class IndependentTrackMuteAuditTest {
    @Test fun sharedChannelCrossTrackEndpointAndOrphanAttackDoNotSilenceSiblingOrEditSource(){
        fun event(t:Long,id:Long,status:Int,a:Int,b:Int)=MidiEvent(t,id,MidiMessage.Channel(status,a,b))
        val a=MidiTrack(1,"Piano",listOf(event(0,1,0xc0,0,0),event(0,2,0xb0,7,73),
            event(0,3,0x90,60,91),event(600,4,0x90,69,78),event(100,5,0xb0,64,110),
            event(900,6,0xb0,64,0)))
        val b=MidiTrack(2,"Shared channel",listOf(event(120,11,0x80,60,37),
            event(240,12,0x90,60,84),event(480,13,0x80,60,41),event(2400,14,0x90,72,99),
            event(3000,15,0x80,72,27)))
        val p=MidiProject("Audition",480,listOf(a,b))
        val original=MidiCodec.write(p)
        assertEquals(2L,p.notes().first{it.onEventId==3L}.offTrackId)
        val view=p.auditionView(setOf(1))
        assertEquals(listOf(12L,14L),view.notes().map{it.onEventId})
        assertFalse(view.timeline().any{it.event.id in setOf(3L,4L,11L)})
        // Release of the sibling's same pitch, controllers and program survive.
        assertEquals(listOf(13L,15L),view.notes().map{it.offEventId})
        assertEquals(p.channelStateAt(0,500),view.channelStateAt(0,500))
        assertEquals(p.channelStateAt(0,900),view.channelStateAt(0,900))
        assertArrayEquals(original,MidiCodec.write(p))
        val all=p.auditionView(setOf(1,2))
        assertTrue(all.notes().isEmpty())
        assertTrue(all.timeline().none{(it.event.message as? MidiMessage.Channel)?.isNoteOn==true})
        assertEquals(p.playbackDurationTicks,all.durationTicks)
        assertEquals(73,all.channelStateAt(0,0).volume)
        assertEquals(110,all.channelStateAt(0,500).sustain)
        assertEquals(0,all.channelStateAt(0,900).sustain)
        assertArrayEquals(original,MidiCodec.write(p))
    }
    @Test fun clipMovementIsProjectedBeforeMuteAndTailLengthIsPreserved(){
        val e=MidiEditor(MidiProject.blank("Moved"))
        val a=e.project.tracks.first().id
        val c=e.createClip(a,0,1920)
        e.insertNote(a,0,60,480,720,80)
        e.moveClip(a,c,3840)
        val b=e.addTrack("Sibling",0)
        e.createClip(b,0,1920);e.insertNote(b,0,65,120,240,91)
        val p=e.project
        val original=MidiCodec.write(p)
        assertEquals(4320L,p.playbackView().notes().single{it.trackId==a}.startTick)
        val view=p.auditionView(setOf(a))
        assertEquals(listOf(65),view.notes().map{it.key})
        assertEquals(p.playbackDurationTicks,view.durationTicks)
        assertArrayEquals(original,MidiCodec.write(p))
    }
}
