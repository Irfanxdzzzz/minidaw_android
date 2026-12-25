package game.papiano.midieditor.audio

import game.papiano.midieditor.midi.*
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Test

/** Real monotonic transport and real scheduling; sink records messages, not a fake transport. */
class ReplayEndpointContractTest {
    private val song=MidiProject("Endpoint",480,listOf(MidiTrack(0,"Probe",listOf(
        MidiEvent(0,0,MidiMessage.Meta(0x51,listOf(0x03,0x0d,0x40))),
        MidiEvent(0,1,MidiMessage.Channel(0xc2,8)),
        MidiEvent(24,2,MidiMessage.Channel(0x92,60,91)),
        MidiEvent(96,3,MidiMessage.Channel(0x82,60,37)),
        MidiEvent(240,4,MidiMessage.Channel(0x92,68,113)),
        MidiEvent(360,5,MidiMessage.Channel(0x82,68,41)),
        MidiEvent(480,6,MidiMessage.Meta(0x2f,emptyList()))
    ))))
    private class Sink:PlaybackOutput {
        val sent=CopyOnWriteArrayList<MidiMessage.Channel>()
        override val isReady=true
        override fun send(status:Int,data1:Int,data2:Int):Boolean { sent.add(MidiMessage.Channel(status,data1,data2));return true }
        override fun resetChannels()=true
        override fun allNotesOff()=true
        override fun click(accent:Boolean)=true
        fun attacks()=sent.filter { it.isNoteOn }.map { it.data1 }
        fun releases()=sent.filter { it.isNoteOff }.map { it.data1 }
    }
    private fun completed(t:MidiTransport) {
        val deadline=System.nanoTime()+4_000_000_000L
        while(t.isPlaying && System.nanoTime()<deadline)Thread.sleep(2)
        assertFalse("transport never completed",t.isPlaying)
        assertNull(t.lastError)
    }
    @Test fun naturalEndAndExplicitSeekToOrPastEndReplayTheActualSequence() {
        val out=Sink()
        MidiTransport(out).use { player ->
            listOf(0L,0L,480L,960L).forEachIndexed { index, tick ->
                out.sent.clear()
                if(index>1)assertTrue(player.seek(tick))
                assertEquals(tick,player.positionTick)
                assertTrue(player.play(song,player.positionTick))
                completed(player)
                assertEquals(listOf(60,68),out.attacks());assertEquals(listOf(60,68),out.releases())
                assertEquals("natural end must publish start for replay",0L,player.positionTick)
            }
        }
    }
    @Test fun regularMidSongResumeAndRecordingFromEndMustNotTriggerReplay() {
        val out=Sink()
        MidiTransport(out).use { player ->
            assertTrue(player.seek(160L))
            assertTrue(player.play(song,player.positionTick))
            completed(player)
            assertEquals(listOf(68),out.attacks())
            out.sent.clear()
            assertTrue(player.seek(480L))
            assertTrue(player.play(song,player.positionTick,960L))
            assertTrue("recording extension ignored",player.isPlaying)
            completed(player)
            assertTrue("earlier notes replayed into recording",out.attacks().isEmpty())
        }
    }
    @Test fun seekBeyondEndpointDuringPlaybackStopsAndRewinds() {
        val e=MidiEditor(MidiProject.blank("Slow"))
        val track=e.project.tracks.single().id
        e.insertNote(track,0,64,0,4800,72)
        val sink=Sink()
        MidiTransport(sink).use { player ->
            assertTrue(player.play(e.project))
            assertTrue(player.isPlaying)
            assertTrue(player.seek(4800))
            assertFalse(player.isPlaying)
            assertEquals(0L,player.positionTick)
            assertTrue(player.play(e.project))
            assertTrue(player.isPlaying)
            assertTrue(player.seek(10000))
            assertFalse(player.isPlaying)
            assertEquals(0L,player.positionTick)
        }
    }
}
