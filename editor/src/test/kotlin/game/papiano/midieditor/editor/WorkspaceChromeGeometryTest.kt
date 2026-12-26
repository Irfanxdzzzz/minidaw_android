package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import org.junit.Assert.*
import org.junit.Test

class WorkspaceChromeGeometryTest {
    @Test fun topRowMenuIsBelowRowAndLowerRowMenuClearsRuler(){
        val high=workspaceMenuTop(320f,46f,76f,4f,0f)
        assertTrue(high>=46f+76f)
        val low=workspaceMenuTop(320f,254f,76f,4f,0f)
        assertTrue(low+48f<=254f-76f)
        assertTrue(low>=38f)
        for(h in listOf(36f,55f,170f,360f)) for(y in listOf(0f,h*.5f,h)) {
            val p=workspaceMenuTop(h,y,60f,8f,14f)
            assertTrue(p>=0 && p<=h)
        }
    }

    @Test fun drawerHeightFollowsFingerRegardlessOfDensityAndCanClose(){
        for(d in listOf(1f,1.75f,3.5f)){
            assertEquals(.25f,railVelocityShare(0f,75*d,300*d),.0001f)
            assertEquals(.75f,railVelocityShare(.25f,150*d,300*d),.0001f)
            assertEquals(0f,railVelocityShare(.25f,-74*d,300*d),.0001f)
            assertEquals(.95f,railVelocityShare(.25f,390*d,300*d),.0001f)
        }
    }

    @Test fun importedTracksAreDisplayedByChannelAndPedalHasItsOwnRow(){
        val editor=MidiEditor(MidiProject.blank("Import"))
        val piano=editor.project.tracks.first().id
        val later=editor.addTrack("Fifth channel",4)
        editor.insertNote(piano,0,60,0L,480L,100)
        editor.insertNote(later,4,72,0L,480L,100)
        editor.setControl(piano,0,10L,64,100)
        editor.moveTrack(later,0)
        val imported=MidiCodec.read(MidiCodec.write(editor.project))
        val before=MidiCodec.write(imported)

        val lanes=arrangementLanes(imported)

        assertEquals(listOf("Piano","Sustain Pedal","Fifth channel"),lanes.map{it.name})
        assertEquals(listOf(listOf(0),listOf(0),listOf(4)),lanes.map{it.channelNumbers})
        assertEquals(0,lanes[1].inlinePedal)
        assertTrue(imported.tracks.none{it.id==lanes[1].id})
        assertArrayEquals(before,MidiCodec.write(imported))
    }

    @Test fun pinchInitialDirectionSelectsOneAxisOrBoth(){
        assertEquals(RollPinchAxis.TIME,rollPinchAxis(-100f,20f))
        assertEquals(RollPinchAxis.PITCH,rollPinchAxis(15f,-90f))
        assertEquals(RollPinchAxis.BOTH,rollPinchAxis(90f,-70f))
    }
}
