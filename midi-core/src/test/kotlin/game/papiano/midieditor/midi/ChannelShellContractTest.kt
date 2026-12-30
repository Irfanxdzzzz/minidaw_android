package game.papiano.midieditor.midi

import org.junit.Assert.*
import org.junit.Test

class ChannelShellContractTest {
    @Test fun deletingLastChildKeepsChannelSetupUntilDeleteChannelAndSurvivesSmfReopen(){
        val e=MidiEditor(MidiProject.blank("Arrangement"))
        val first=e.project.tracks.single().id
        e.setChannelControl(first,0,0,7,73)
        e.setChannelProgram(first,0,0,42)
        e.setChannelControl(first,0,12,64,101)
        e.insertNote(first,0,70,32,140,115)
        val other=e.addTrack("Bass",3,34)
        e.insertNote(other,3,34,0,240,67)
        val baseline=e.project
        e.deleteTrack(first)
        val edited=e.project
        assertFalse(edited.tracks.any{it.id==first})
        assertEquals(setOf(0,3),edited.tracks.flatMap{it.channelNumbers}.toSet())
        assertEquals(0,edited.tracks.single{it.isChannelSetup}.channelNumbers.single())
        assertEquals(0,edited.notes().count{it.channel==0})
        assertEquals(baseline.notes().filter{it.channel==3},edited.notes())
        val loaded=MidiCodec.read(MidiCodec.write(edited))
        assertEquals(listOf(0),loaded.tracks.single{it.isChannelSetup}.channelNumbers)
        val state=loaded.channelStateAt(0,18)
        assertEquals(73,state.volume);assertEquals(42,state.program);assertEquals(101,state.sustain)
        assertTrue(e.undo());assertSame(baseline,e.project);assertTrue(e.redo())
        e.deleteChannel(0)
        assertEquals(setOf(3),e.project.tracks.flatMap{it.channelNumbers}.toSet())
        e.deleteChannel(3)
        assertTrue(e.project.tracks.all{it.channelNumbers.isEmpty()})
        val blank=MidiCodec.read(MidiCodec.write(e.project))
        assertTrue(blank.tracks.all{it.channelNumbers.isEmpty()})
        val replacement=e.addTrack("Again",0,12)
        e.insertNote(replacement,0,60,0,120,71)
        assertEquals(71,e.project.notes().single().velocity)
    }
}
