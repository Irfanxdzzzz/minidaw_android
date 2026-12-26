package game.papiano.midieditor.audio

import game.papiano.midieditor.midi.*
import org.junit.Assert.*
import org.junit.Test

class RecordedClockContractTest {
    @Test fun nonzeroOriginAndTempoChangeUseEventTimeNotDispatchTime(){
        val editor=MidiEditor(MidiProject.blank("Record clock"))
        val row=editor.project.tracks.single().id
        val ppq=editor.project.ppq.toLong()
        editor.setTempo(row,ppq,60.0)
        val startNs=4_000_000_000L
        val clock=MidiCaptureClock(editor.project,startNs,250_000L,ppq*8)
        assertEquals(ppq/2,clock.tickAt(startNs))
        assertEquals(ppq,clock.tickAt(startNs+250_000_000L))
        assertEquals(ppq+ppq/2,clock.tickAt(startNs+750_000_000L))
        assertEquals(ppq*8,clock.tickAt(startNs+100_000_000_000L))
    }
}
