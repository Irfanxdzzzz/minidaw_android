package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.*
import org.junit.Assert.*
import org.junit.Test

class ChannelHierarchyTest {
    private fun rows(p:MidiProject)=arrangementDisplayRows(p,arrangementLanes(p))
    @Test fun twoChildrenAndSustainHaveOneHeaderAndNoDuplicateOrSyntheticMidiEvents(){
        val e=MidiEditor(MidiProject.blank("Project"))
        val first=e.project.tracks.first().id
        val other=e.addChannelTrack("Left",0);val pedal=e.ensureSustainTrack(0)
        val bass=e.addTrack("Bass",3,34);val project=e.project
        val before=MidiCodec.write(project)
        val r=rows(project)
        assertEquals(listOf(0,3),r.mapNotNull{it.headerChannel})
        assertEquals(listOf(first,other,pedal,bass),r.map{it.id})
        assertEquals(listOf(0,null,null,3),r.map{it.headerChannel})
        val pedalLane=r.single{it.id==pedal}
        assertEquals(0,pedalLane.pedalChannel)
        assertTrue("Dedicated automation lane owns editable clips",pedalLane.clipRow)
        assertFalse("Dedicated automation lane cannot receive note drops",pedalLane.noteRow)
        assertTrue(r.filter{it.id!=pedal}.all{it.clipRow&&it.noteRow})
        assertFalse("Inline automation is a view of channel data",ArrangementLane(-2,"Sustain",listOf(0),inlinePedal=0).clipRow)
        assertTrue(r.indexOfFirst{it.id==pedal}<r.indexOfFirst{it.headerChannel==3})
        assertArrayEquals(before,MidiCodec.write(project))
        e.deleteChannel(3);e.deleteChannel(0)
        assertTrue(rows(e.project).isEmpty())
        e.addTrack("New",2,51)
        assertEquals(listOf(2),rows(e.project).mapNotNull{it.headerChannel})
    }
    @Test fun mixedSourceIsNotCopiedAndSetupShellIsAHeaderNotAnEditableChild(){
        val p=MidiProject("Import",480,listOf(MidiTrack(5,"Mixed",listOf(
            MidiEvent(20,3,MidiMessage.Channel(0x94,67,101)),MidiEvent(30,4,MidiMessage.Channel(0x84,67,9)),
            MidiEvent(40,5,MidiMessage.Channel(0x96,45,83)),MidiEvent(90,6,MidiMessage.Channel(0x86,45,12)))) ))
        assertEquals(listOf(4,6),rows(p).mapNotNull{it.headerChannel})
        assertEquals(1,rows(p).count{it.id==5L})
        val e=MidiEditor(p);e.deleteTrack(5)
        val saved=MidiCodec.read(MidiCodec.write(e.project))
        assertEquals(listOf(4,6),rows(saved).mapNotNull{it.headerChannel})
        assertTrue(arrangementLanes(saved).isEmpty())
        assertTrue("Setup-only shells cannot own MIDI clips",rows(saved).all{it.channelOnly&&!it.clipRow&&!it.noteRow})
    }
}
