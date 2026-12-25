package game.papiano.midieditor.audio
import game.papiano.midieditor.midi.MidiEvent
import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.MidiTrack
import java.util.concurrent.CopyOnWriteArrayList

/** Standalone JVM smoke suite; no Android device or fake sound generation. */
object PlaybackPlanSmoke {
    private val project=MidiProject("Transport contract",480,listOf(MidiTrack(0,"Fixture",listOf(
        MidiEvent(0,0,MidiMessage.Meta(0x51,listOf(0x01,0x86,0xa0))), // 100,000 us/qn
        MidiEvent(0,1,MidiMessage.Meta(0x58,listOf(3,2,24,8))),
        MidiEvent(0,2,MidiMessage.Channel(0xc0,0)),
        MidiEvent(0,3,MidiMessage.Channel(0xb0,64,127)),
        MidiEvent(0,4,MidiMessage.Channel(0x90,60,90)),
        MidiEvent(240,5,MidiMessage.Channel(0x80,60)),
        MidiEvent(480,6,MidiMessage.Meta(0x51,listOf(0x03,0x0d,0x40))), // 200,000 us/qn
        MidiEvent(720,7,MidiMessage.Channel(0xb0,64,0)),
        MidiEvent(960,8,MidiMessage.Meta(0x2f,emptyList()))
    ))))

    private class Sink : PlaybackOutput {
        val messages=CopyOnWriteArrayList<MidiMessage.Channel>()
        @Volatile var resets=0
        @Volatile var panics=0
        @Volatile var clicks=0
        @Volatile override var isReady=true
        override fun send(status:Int,data1:Int,data2:Int):Boolean {
            messages.add(MidiMessage.Channel(status,data1,data2))
            return true
        }
        override fun resetChannels():Boolean { resets++; return true }
        override fun allNotesOff():Boolean { panics++; return true }
        override fun click(accent:Boolean):Boolean { clicks++; return true }
    }

    private fun await(test:()->Boolean) {
        val deadline=System.nanoTime()+2_000_000_000
        while(!test() && System.nanoTime()<deadline) Thread.sleep(5)
        check(test()) { "Timed out waiting for transport state" }
    }

    @JvmStatic fun main(args:Array<String>) {
        val p=PlaybackPlan(project,1440)
        check(p.events.map { it.microseconds } == listOf(0L,0L,0L,50_000L,200_000L))
        check(p.endUs==500_000L && p.endTick==1440L)
        check(p.firstAtOrAfter(240)==3 && p.firstAtOrAfter(241)==4)
        check(p.nextBeat(0)==(0L to true) && p.nextBeat(1)==(480L to false))
        check(p.nextBeat(961)==(1440L to true))
        val sink=Sink()
        MidiTransport(sink).use { t ->
            t.setMetronome(true)
            check(t.play(project,0,1440))
            await { sink.messages.any { it.isNoteOff } }
            t.pause()
            val tick=t.positionTick
            check(!t.isPlaying && tick>0)
            Thread.sleep(15)
            check(t.positionTick==tick && sink.panics==1)
            check(t.seek(480) && t.positionTick==480L)
            sink.messages.clear()
            check(t.play(project,480,1440))
            // CC64 restored then released note replayed as NoteOn + NoteOff.
            val pedal=sink.messages.indexOfFirst { it.command==0xb0 && it.data1==64 && it.data2==127 }
            val on=sink.messages.indexOfFirst { it.isNoteOn }
            val off=sink.messages.indexOfFirst { it.isNoteOff }
            check(pedal>=0 && on>pedal && off>on)
            await { sink.messages.any { it.command==0xb0 && it.data1==64 && it.data2==0 } }
            check(t.isPlaying) // minimumEndTick continues after original release.
            t.stop()
            check(!t.isPlaying && t.positionTick==0L && sink.panics>=2 && sink.clicks>0)
            sink.isReady=false
            check(!t.play(project,0) && t.lastError!=null)
        }
        println("Playback: ordered tick events, tempo change, meter accent, pause/seek pedal restore, recording tail, stop/disconnect passed.")
    }
}
