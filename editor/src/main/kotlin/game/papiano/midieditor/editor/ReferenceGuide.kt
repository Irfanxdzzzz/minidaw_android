package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiNote
import game.papiano.midieditor.midi.MidiNoteIndex
import game.papiano.midieditor.midi.MidiProject

/** One bounded initial frame for entering the editor or publishing an immutable edit.
 * It is prepared on a worker, never in pointer input or the drawing callback. */
internal class ReferenceRequest(val row:Long,val clip:Long?,val camera:RollViewport,val budget:Int) {
    fun prepare(project:MidiProject):ReferenceFrame? {
        val raw=project.noteIndex
        if(project.tracks.none{it.id!=row && raw.notesForTrack(it.id).isNotEmpty()})return null
        val offset=if(clip==null)0L else project.clipsForTrack(row).firstOrNull{it.id==clip}?.offset ?: return null
        val index=project.playbackView().noteIndex
        val v=referenceWindow(camera,offset)
        return ReferenceFrame(project,row,clip,index,index.previewOtherTracks(row,v.ticks.first,v.ticks.last,
            v.lowKey,v.highKey,budget))
    }
}
internal class ReferenceFrame(private val project:MidiProject,private val row:Long,private val clip:Long?,
    val index:MidiNoteIndex,val notes:List<MidiNote>) {
    fun matches(now:MidiProject,currentRow:Long,currentClip:Long?)=
        project===now && row==currentRow && clip==currentClip
}
