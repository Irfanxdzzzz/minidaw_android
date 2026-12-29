package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.*
import org.junit.Assert.*
import org.junit.Test

class VelocityStrokeTest{
    private fun note(id:Long,tick:Long)=MidiNote(1,id,id+100000,0,60,tick,tick+10,64)
    @Test fun sparseTouchSamplesInterpolateAcrossEveryChordAndReverse(){
        val notes=listOf(note(1,0),note(2,10),note(3,10),note(4,20),note(5,30))
        val stroke=VelocityStroke(notes){true}
        stroke.segment(0.0,1,20.0,127)
        assertEquals(mapOf(1L to 1,2L to 64,3L to 64,4L to 127),stroke.values)
        stroke.segment(20.0,127,10.0,21);stroke.segment(10.0,21,10.0,32)
        assertEquals(mapOf(1L to 1,2L to 32,3L to 32,4L to 127),stroke.values)
    }
    @Test fun narrowSegmentDoesNotScanWholeSongAndHonorsClipFilter(){
        val notes=(0L until 60000L).map{note(it,it*2)}
        var tested=0
        val stroke=VelocityStroke(notes){tested++;it.onEventId%2==0L}
        stroke.segment(999.5,1,1006.5,127)
        assertEquals(4,tested)
        assertEquals(setOf(500L,502L),stroke.values.keys)
    }
    @Test fun oneRealEditAndUndoPreserveTimingIdentityAndNumberOfNotes(){
        val editor=MidiEditor(MidiProject.blank("Stroke"))
        val row=editor.project.tracks.single().id
        listOf(0L,120L,240L).forEach{t->editor.insertNote(row,0,60,t,t+40,80)}
        val before=editor.project.noteIndex.notesForTrack(row)
        val stroke=VelocityStroke(before){true}
        stroke.segment(0.0,127,240.0,1)
        editor.editNotes(before){it.copy(velocity=stroke.values.getValue(it.onEventId))}
        assertEquals(before.mapIndexed{i,n->n.copy(velocity=listOf(127,64,1)[i])},editor.project.noteIndex.notesForTrack(row))
        assertTrue(editor.undo());assertEquals(before,editor.project.noteIndex.notesForTrack(row))
    }
}
