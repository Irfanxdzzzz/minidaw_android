package game.papiano.midieditor

import game.papiano.midieditor.midi.*
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ParkedClipNotesTest {
    @get:Rule val temp=TemporaryFolder()
    private data class Wire(val row:Int,val tick:Long,val status:Int,val key:Int,val value:Int)
    private fun wire(p:MidiProject):List<Wire>{
        val bytes=MidiCodec.write(p)
        assertEquals(1,MidiSystem.getMidiFileFormat(bytes.inputStream()).type)
        val seq=MidiSystem.getSequence(bytes.inputStream())
        assertEquals(p.ppq,seq.resolution)
        return seq.tracks.flatMapIndexed{r,t->(0 until t.size()).mapNotNull{j->
            val e=t[j];(e.message as? ShortMessage)?.let{Wire(r,e.tick,it.status,it.data1,it.data2)}
        }}
    }
    @Test fun splitSiblingWithIdenticalKeyNeverBorrowsParkedSourceAndFolderReloadKeepsPrivateEdits(){
        val row=MidiTrack(17,"Piano",listOf(
            MidiEvent(0,102,MidiMessage.Channel(0xb3,0,2)),MidiEvent(0,350,MidiMessage.Channel(0xb3,32,5)),
            MidiEvent(0,411,MidiMessage.Channel(0xc3,41)),MidiEvent(20,9,MidiMessage.Channel(0x93,60,74)),
            MidiEvent(90,128,MidiMessage.Channel(0x83,60,27)),MidiEvent(1100,25,MidiMessage.Channel(0x93,60,97)),
            MidiEvent(1350,280,MidiMessage.Channel(0x83,60,9)),MidiEvent(1920,281,MidiMessage.Meta(0x2f,emptyList()))))
        val ctrl=MidiTrack(42,"Pedal",listOf(MidiEvent(10,1000,MidiMessage.Meta(0x51,listOf(7,161,32))),
            MidiEvent(75,901,MidiMessage.Channel(0xb3,64,99)),MidiEvent(220,999,MidiMessage.Channel(0xb3,64,0))))
        val e=MidiEditor(MidiProject("Sibling",480,listOf(row,ctrl)))
        e.splitClip(17,0,960);e.moveClip(17,1,2400)
        val before=e.project;val bytes=MidiCodec.write(before)
        val payload=MidiClipboard.capture(before,setOf(9))
        val note=e.pasteFrame(before.planPaste(payload,17,1200,ownerClipId=0)).single()
        assertSame(row,e.project.tracks[0]);assertEquals(before.clipLayout,e.project.clipLayout)
        assertTrue(e.project.visibleParts(note).isEmpty());assertArrayEquals(bytes,MidiCodec.write(e.project))
        assertEquals(note,e.project.rollNoteIndex(17,0).hitNote(17,1200,1200,60))
        assertNotEquals(note,e.project.rollNoteIndex(17,1).hitNote(17,1200,1200,60))
        assertFalse(e.project.visibleClipNotes(17,1).any{it.onEventId==note.onEventId})
        val folder=ProjectStore(temp.newFolder());val open=folder.create(e.project)
        folder.rename(open.id,"Renamed");val loaded=folder.open(open.id).project
        assertArrayEquals(bytes,MidiCodec.write(loaded));val l=MidiEditor(loaded)
        val parked=loaded.ownedNotes.single().note
        assertEquals(1200L,parked.startTick);assertEquals(0L,parked.trackId)
        l.resizeClip(0,0,20,1440)
        // Same-pitch raw overlap, but distinctly different timeline sources; both releases exact.
        val expected=wire(before)+listOf(Wire(0,1200,0x93,60,74),Wire(0,1270,0x83,60,27))
        assertEquals(expected.sortedWith(compareBy<Wire>{it.row}.thenBy{it.tick}),wire(l.project))
        assertEquals(listOf(parked),l.project.visibleClipNotes(0,0,1200,1270))
        l.transformFrame(setOf(parked.onEventId),20,2,NoteTransform.MOVE);l.setFrameLength(setOf(parked.onEventId),100)
        l.updateNote(l.project.noteIndex.byId(parked.onEventId)!!,velocity=49)
        assertTrue(wire(l.project).contains(Wire(0,1220,0x93,62,49)))
        l.splitClip(0,0,1260)
        assertEquals(1,wire(l.project).count{it.key==62&&it.status==0x93})
        assertTrue(wire(l.project).contains(Wire(0,1320,0x83,62,27)))
        l.deleteFrame(setOf(parked.onEventId));assertFalse(wire(l.project).any{it.key==62})
        assertTrue(l.undo());assertTrue(wire(l.project).contains(Wire(0,1320,0x83,62,27)))
        assertTrue(e.undo());assertSame(before,e.project)
    }
    @Test fun importedImplicitClipStaysFrozenAndSavedUntilManualExtensionEvenWithCrossTrackRelease(){
        val e=MidiEditor(MidiProject("Split endpoint",480,listOf(MidiTrack(4,"On",listOf(
            MidiEvent(100,8,MidiMessage.Channel(0x95,72,23)))),MidiTrack(8,"Off",listOf(
            MidiEvent(130,99,MidiMessage.Channel(0x95,72,0)))))))
        val before=e.project;val c=before.clipsForTrack(4).single()
        val bytes=MidiCodec.write(before);val clip=MidiClipboard.capture(before,setOf(8))
        val note=e.pasteFrame(before.planPaste(clip,4,240,74,ownerClipId=c.id)).single()
        assertArrayEquals(bytes,MidiCodec.write(e.project));assertEquals(130L,e.project.playbackDurationTicks)
        e.deleteFrame(setOf(note.onEventId));assertTrue(e.project.ownedNotes.isEmpty())
        assertArrayEquals("Deleting the last private note must not rewrite the on-track EOT",bytes,MidiCodec.write(e.project))
        assertTrue(e.undo());assertEquals(note,e.project.ownedNotes.single().note)
        e.resizeClip(4,c.id,100,256)
        assertTrue(wire(e.project).contains(Wire(0,240,0x95,74,23)))
        assertTrue(wire(e.project).contains(Wire(1,256,0x95,74,0)))
        assertEquals(270L,note.endTick)
        e.resizeClip(4,c.id,100,270)
        assertTrue(wire(e.project).contains(Wire(1,270,0x95,74,0)))
    }
    @Test fun placementLeftOfMovedClipUsesSignedSourceButNeverCreatesNegativePublicMidi(){
        val e=MidiEditor(MidiProject.blank("Left"))
        val c=e.createClip(0,0,480);val n=e.insertNote(0,0,60,0,60,80);e.moveClip(0,c,480)
        val before=e.project;val clip=MidiClipboard.capture(before,setOf(n.onEventId))
        assertThrows(IllegalArgumentException::class.java){before.planPaste(clip,0,-481,ownerClipId=c)}
        val left=e.pasteFrame(before.planPaste(clip,0,-360,66,ownerClipId=c)).single()
        assertEquals(-360L,left.startTick)
        assertEquals(left,e.project.rollNoteIndex(0,c).hitNote(0,-350,-350,66))
        assertArrayEquals(MidiCodec.write(before),MidiCodec.write(e.project))
        e.resizeClip(0,c,110,960);assertTrue(wire(e.project).contains(Wire(0,120,0x90,66,80)))
        assertTrue(wire(e.project).contains(Wire(0,180,0x80,66,0)))
        val again=MidiClipboard.capture(e.project,setOf(left.onEventId),bounds=MidiSelectionBounds(-370,-295))
        assertEquals(-370L,again.originTick);assertEquals(10L,again.previewNotes(1).single().startOffset)
        val copied=e.pasteFrame(e.project.planPaste(again,0,-240,70,ownerClipId=c)).single()
        assertNotEquals(left.onEventId,copied.onEventId)
        assertTrue(wire(e.project).contains(Wire(0,250,0x90,70,80)))
        e.insertNote(0,0,72,-200,-120,41,ownerClipId=c)
        assertTrue(wire(e.project).contains(Wire(0,280,0x90,72,41)))
    }
}
