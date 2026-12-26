package game.papiano.midieditor.audio

import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Hold the actual preparation worker immediately before its handoff to MidiTransport. */
class PendingTransportContractTest {
    private val song=MidiEditor(MidiProject.blank("Timing")).run{
        insertNote(project.tracks.single().id,0,60,0,4800,85)
        project
    }
    private class Sink:PlaybackOutput {
        val effects=AtomicInteger()
        override val isReady=true
        override fun send(status:Int,data1:Int,data2:Int):Boolean {effects.incrementAndGet();return true}
        override fun resetChannels():Boolean {effects.incrementAndGet();return true}
        override fun allNotesOff():Boolean {effects.incrementAndGet();return true}
        override fun click(accent:Boolean):Boolean {effects.incrementAndGet();return true}
    }
    @Test fun stopBeforeWorkerEntryCancelsBothPlaybackAndRecordingWithoutSendingAnything() {
        for(record in listOf(false,true)){
            val sink=Sink()
            MidiTransport(sink).use{transport->
                val reserved=transport.reserveRequest()
                val beforeHandoff=CountDownLatch(1);val release=CountDownLatch(1)
                val started=AtomicBoolean(true)
                val worker=thread(isDaemon=true){
                    val playback=song.playbackView()
                    beforeHandoff.countDown()
                    if(release.await(5,TimeUnit.SECONDS))
                        started.set(transport.playReserved(reserved,playback,0,if(record)10000L else 0L))
                }
                try{
                    assertTrue(beforeHandoff.await(5,TimeUnit.SECONDS))
                    transport.stop()
                    val effectsAfterStop=sink.effects.get()
                    release.countDown();worker.join(5000)
                    assertFalse(worker.isAlive);assertFalse(started.get());assertFalse(transport.isPlaying)
                    assertEquals(effectsAfterStop,sink.effects.get())
                }finally{release.countDown()}
            }
        }
    }
    @Test fun staleSeekCannotMoveNewStoppedCursorOrCancelNewPlayingTake() {
        val sink=Sink()
        MidiTransport(sink).use{transport->
            val seek=transport.reserveRequest();val play=transport.reserveRequest()
            assertFalse(transport.seekReserved(seek,143L))
            assertEquals(0L,transport.positionTick)
            assertTrue(transport.playReserved(play,song,0L,10000L))
            assertFalse(transport.seekReserved(seek,20000L))
            assertTrue(transport.isPlaying)
            transport.close()
            assertFalse(transport.playReserved(play,song))
        }
    }
}
