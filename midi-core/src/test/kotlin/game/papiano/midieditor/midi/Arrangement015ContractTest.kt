package game.papiano.midieditor.midi

import org.junit.Assert.*
import org.junit.Test

class Arrangement015ContractTest {
    private fun values(p:MidiProject)=p.playbackView().controlIndex.query(0,64,0,20000)
        .map{it.event.tick to (it.event.message as MidiMessage.Channel).data2}

    @Test fun sharedPedalStaysExactAcrossSplitMoveTrimDeleteAndRestore() {
        val e=MidiEditor(MidiProject.blank("Pedal editing"))
        val pedal=e.ensureSustainTrack(0)
        e.createClip(pedal,0,960)
        e.setControl(pedal,0,100,64,98)
        e.setControl(pedal,0,640,64,35)
        val original=values(e.project)
        e.splitClip(pedal,0,480)
        assertEquals(original,values(e.project))
        e.moveClip(pedal,1,960)
        assertEquals(listOf(100L to 98,480L to 0,960L to 98,1120L to 35),values(e.project))
        e.resizeClip(pedal,1,1080,1440)
        assertEquals(listOf(100L to 98,480L to 0,1080L to 98,1120L to 35),values(e.project))
        e.deleteClip(pedal,1);e.deleteClip(pedal,0)
        assertTrue(e.project.clipsForTrack(pedal).isEmpty())
        assertTrue(values(e.project).isEmpty())
        e.createDefaultClip(pedal,310,120)
        assertTrue(values(e.project).isEmpty())
        assertTrue(e.undo());assertTrue(e.undo());assertTrue(e.undo())
        assertEquals(2,e.project.clipsForTrack(pedal).size)
    }
    @Test fun emptyClipUsesFloorMeterAndNextClipBoundary() {
        val e=MidiEditor(MidiProject("Six eight",101,listOf(MidiTrack(0,"Keys",listOf(
            MidiEvent(0,3,MidiMessage.Meta(0x58,listOf(6,3,24,8))))))))
        val c=e.createDefaultClip(0,55)
        val clip=e.project.clipsForTrack(0).single()
        assertEquals(50L,clip.startTick);assertEquals(353L,clip.endTick)
        e.moveClip(0,c,250)
        val added=e.createDefaultClip(0,67,1)
        val other=e.project.clipsForTrack(0).single{it.id==added}
        assertEquals(67L,other.startTick);assertEquals(250L,other.endTick)
    }
}
