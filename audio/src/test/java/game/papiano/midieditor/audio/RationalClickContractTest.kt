package game.papiano.midieditor.audio

import game.papiano.midieditor.midi.*
import org.junit.Assert.*
import org.junit.Test

class RationalClickContractTest {
    @Test fun oddPpqClicksMeetGridAndNewMeterWithoutAccumulatedTruncation() {
        val change=3459L
        val p=MidiProject("Odd meter",481,listOf(MidiTrack(0,"Click",listOf(
            MidiEvent(0L,0L,MidiMessage.Meta(0x58,listOf(7,3,24,8))),
            MidiEvent(change,1L,MidiMessage.Meta(0x58,listOf(3,6,24,8)))))))
        val schedule=PlaybackSchedule(p)
        var from=0L
        for(i in 0L..14){
            val expected=i*481*4/8
            assertEquals(expected to (i%7==0L),schedule.nextBeat(from))
            assertEquals(expected to (i%7==0L),schedule.nextBeat(expected))
            from=expected+1
        }
        assertEquals(change to true,schedule.nextBeat(3368))
        // High-resolution denominator 64 is a real authored signature, not a 4/4 fallback.
        for(i in 1L..48){
            val prior=change+(i-1)*481*4/64
            assertEquals((change+i*481*4/64) to (i%3==0L),schedule.nextBeat(prior+1))
        }
        assertEquals(Long.MAX_VALUE,schedule.nextBeat(Long.MAX_VALUE).first)
    }
}
