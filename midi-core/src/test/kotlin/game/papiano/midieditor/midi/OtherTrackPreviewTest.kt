package game.papiano.midieditor.midi

import org.junit.Assert.*
import org.junit.Test

/** Visual references use the rendered project timeline, not the active clip's raw MIDI index. */
class OtherTrackPreviewTest {
    private fun note(row:Long,id:Long,ch:Int,key:Int,tick:Long,end:Long=tick+1)=
        MidiNote(row,id,id+1,ch,key,tick,end,96)

    @Test fun denseActivePartCannotCrowdOutSiblingOrOtherChannel() {
        val dense=List(16384){note(1L,it*2L,0,60,it.toLong())}
        val sibling=note(2,50000,0,60,667)
        val other=note(3,50002,5,63,1222)
        val x=MidiNoteIndex((dense+listOf(sibling,other)).sortedBy{it.startTick})
        // Reproduce #85: the all-track sampler spent its key-60 slot on the editable row.
        assertFalse(sibling in x.preview(null,0,16384,60,63,2).filter { it.trackId!=1L })
        assertEquals(listOf(sibling,other),x.previewOtherTracks(1,0,16384,60,63,2))
        assertEquals(listOf(sibling),x.previewOtherTracks(1,0,16384,60,60,1))
        assertEquals(listOf(other),x.previewOtherTracks(1,900,1600,60,63,2))
        assertTrue(x.previewOtherTracks(1,0,16384,60,63,0).isEmpty())
        assertSame(dense[667],x.hitNote(1,667,667,60))
        assertEquals(dense.size,x.notesForTrack(1).size)
    }

    @Test fun movedTrimmedSplitAndParkedSourcesStayAtTheirActualSongPositions() {
        val e=MidiEditor(MidiProject.blank("Reference"))
        val active=e.project.tracks.first().id
        val a=e.createClip(active,0,960)
        e.insertNote(active,0,60,0,120,90)
        e.moveClip(active,a,960)
        val sibling=e.addTrack("Sibling",0)
        val b=e.createClip(sibling,0,960)
        e.insertNote(sibling,0,64,0,120,100)
        e.insertNote(sibling,0,67,240,720,110)
        e.moveClip(sibling,b,960)
        e.resizeClip(sibling,b,1080,1680) // raw note 0..120 is fully parked
        e.splitClip(sibling,b,1440) // raw 240..720 now has two visible spans
        // A split alone preserves a held note. Separate its second half by a real gap.
        val second=e.project.clipsForTrack(sibling).last()
        e.moveClip(sibling,second.id,1680)
        val ch2=e.addTrack("Other channel",1)
        val c=e.createClip(ch2,0,480)
        e.insertNote(ch2,1,72,0,200,80)
        e.moveClip(ch2,c,1300)
        val p=e.project
        val before=MidiCodec.write(p)
        val offset=p.clipsForTrack(active).single().offset
        val visual=p.playbackView().noteIndex
        fun local(from:Long,to:Long)=visual.previewOtherTracks(active,from+offset,to+offset,0,127,64)
            .map{Triple(it.key,it.startTick-offset,it.endTick-offset)}
        assertEquals(listOf(Triple(67,240L,480L),Triple(72,340L,540L),Triple(67,720L,960L)),local(0,960))
        assertEquals(listOf(Triple(72,340L,540L)),local(500,520))
        assertTrue(local(540,720).isEmpty())
        assertArrayEquals(before,MidiCodec.write(p)) // reading ghosts is not an edit
        assertTrue(p.rollNoteIndex(active,a).query(active,0,960).none{it.trackId!=active})
    }
}
