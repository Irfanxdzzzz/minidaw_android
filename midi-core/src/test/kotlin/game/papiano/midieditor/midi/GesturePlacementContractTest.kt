package game.papiano.midieditor.midi

import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

class GesturePlacementContractTest {
    private data class Event(val tick:Long,val status:Int,val d1:Int,val d2:Int)
    private fun exported(p:MidiProject)=MidiSystem.getSequence(MidiCodec.write(p).inputStream()).tracks.flatMap{r->
        (0 until r.size()).mapNotNull{i->val e=r[i];(e.message as? ShortMessage)?.let{Event(e.tick,it.status,it.data1,it.data2)}}
    }
    @Test fun signedSnapDoesNotJumpBackwardOrDriftWhenStartIsOffGrid(){
        val deltas=(-300..300).map{MidiFrame.snapDelta(it.toLong(),120)}
        assertTrue(deltas.zipWithNext().all{it.second>=it.first})
        assertEquals(73L,73+MidiFrame.snapDelta(-1,120))
        assertEquals(-120L,MidiFrame.snapDelta(-60,120))
        assertEquals(120L,MidiFrame.snapDelta(60,120))
        assertEquals(-17L,MidiFrame.snapDelta(-17,0))
    }
    @Test fun leftAndRightPreserveEncodingAndCcAndDoNotMintNotes(){
        val e=MidiEditor(MidiProject("Mixed",480,listOf(MidiTrack(8,"Note+pedal",listOf(
            MidiEvent(73,5,MidiMessage.Channel(0x94,60,99)),MidiEvent(85,7,MidiMessage.Channel(0xb4,64,51)),
            MidiEvent(180,6,MidiMessage.Channel(0x84,60,35)),MidiEvent(220,8,MidiMessage.Channel(0xb4,64,0)))))))
        val before=e.project
        assertTrue(before.controlIndex.hasController(4,64));assertFalse(before.controlIndex.hasController(3,64))
        assertNull(before.sustainTrackForChannel(4));assertFalse(e.canUndo)
        e.transformFrame(setOf(5),20,0,NoteTransform.LEFT)
        e.transformFrame(setOf(5),9,0,NoteTransform.RIGHT)
        val n=e.project.noteIndex.byId(5)!!
        assertEquals(93L,n.startTick);assertEquals(189L,n.endTick);assertEquals(6L,n.offEventId)
        assertEquals(listOf(Event(85,0xb4,64,51),Event(93,0x94,60,99),
            Event(189,0x84,60,35),Event(220,0xb4,64,0)),exported(e.project))
        assertTrue(e.undo());assertTrue(e.undo());assertSame(before,e.project)
        e.transformFrame(setOf(5),500,0,NoteTransform.LEFT)
        assertEquals(179L,e.project.noteIndex.byId(5)!!.startTick)
    }
    @Test fun stagedPasteIsNonmutatingAndUsesPreviewNotTransportCursor(){
        val e=MidiEditor(MidiProject.blank("Placement"))
        val a=e.insertNote(0,0,60,73,108,77)
        val before=e.project;val clip=MidiClipboard.capture(before,setOf(a.onEventId))
        assertEquals(0L,clip.originTrackId);assertEquals(35L,clip.previewNotes(1).single().endOffset)
        val abandoned=before.planPaste(clip,0,1019,80)
        assertSame(before,e.project);assertEquals(1,before.notes().size)
        val placed=before.planPaste(clip,0,1277,62)
        e.pasteFrame(placed)
        assertEquals(listOf(Event(1277,0x90,62,77),Event(1312,0x80,62,0)),exported(e.project).filter{it.d1==62})
        assertThrows(IllegalArgumentException::class.java){e.pasteFrame(abandoned)}
        assertTrue(e.undo());assertSame(before,e.project)
    }
    @Test fun actualClipCopiesSilencePartialNotesAndIndependentSource(){
        val e=MidiEditor(MidiProject.blank("Clip clipboard"))
        val id=e.createClip(0,0,480);val raw=e.insertNote(0,0,65,90,330,84)
        e.resizeClip(0,id,40,280);e.moveClip(0,id,900)
        val before=e.project;val copied=MidiClipClipboard.capture(before,0,id)
        assertEquals(240L,copied.durationTicks)
        assertEquals(50L,copied.previewNotes(1).single().startOffset)
        assertThrows(IllegalArgumentException::class.java){before.validateClipPaste(copied,0,901)}
        assertSame(before,e.project)
        val pasted=e.pasteClip(copied,0,1300)
        assertEquals(listOf(Event(950,0x90,65,84),Event(1140,0x80,65,0),Event(1350,0x90,65,84),Event(1540,0x80,65,0)),exported(e.project).filter{it.d1==65})
        val duplicate=e.project.notes().single{it.onEventId!=raw.onEventId}
        e.updateNote(duplicate,velocity=111)
        assertEquals(listOf(84,111),exported(e.project).filter{it.d1==65 && it.status==0x90}.map{it.d2})
        assertTrue(e.undo());assertTrue(e.undo());assertSame(before,e.project)
        assertFalse(e.project.clipsForTrack(0).any{it.id==pasted})
    }
    @Test fun wholeClipDuplicateRoutesBothEndpointsToDestinationChannelAndKeepsControllerOwnership(){
        val p=MidiProject("Separate release",480,listOf(
            MidiTrack(0,"Piano",listOf(MidiEvent(0,1,MidiMessage.Channel(0xc0,0,0)),
                MidiEvent(40,2,MidiMessage.Channel(0x90,60,93)),
                MidiEvent(50,3,MidiMessage.Channel(0xb0,64,111)),
                MidiEvent(160,4,MidiMessage.Channel(0xb0,64,0)))),
            MidiTrack(1,"Piano release",listOf(MidiEvent(120,5,MidiMessage.Channel(0x80,60,37)))),
            MidiTrack(2,"Viola",listOf(MidiEvent(0,6,MidiMessage.Meta(0x20,listOf(1))),
                MidiEvent(0,7,MidiMessage.Channel(0xc1,41,0)),MidiEvent(10,8,MidiMessage.Channel(0xb1,7,90))))))
        val e=MidiEditor(p)
        val source=e.project.clipsForTrack(0).single()
        val before=e.project
        val clipboard=MidiClipClipboard.capture(before,0,source.id)
        assertEquals(source.endTick-source.startTick,clipboard.durationTicks)
        val target=960L
        val created=e.pasteClip(clipboard,2,target)
        val clip=e.project.clipsForTrack(2).single{it.id==created}
        assertEquals(target to target+clipboard.durationTicks,clip.startTick to clip.endTick)
        val original=exported(before)
        val rendered=exported(e.project)
        assertEquals(original.filter{it.status and 0xf0 != 0x90 && it.status and 0xf0 != 0x80},
            rendered.filter{it.status and 0xf0 != 0x90 && it.status and 0xf0 != 0x80})
        val copiedStart=target+40-source.startTick
        assertTrue(rendered.contains(Event(copiedStart,0x91,60,93)))
        assertTrue(rendered.contains(Event(copiedStart+80,0x81,60,37)))
        assertTrue(rendered.contains(Event(40,0x90,60,93)))
        assertTrue(rendered.contains(Event(120,0x80,60,37)))
        assertEquals(before.tracks[0],e.project.tracks[0])
        assertEquals(before.tracks[1],e.project.tracks[1])
        assertTrue(e.undo());assertSame(before,e.project)
    }
    @Test fun clipCopyToAmbiguousMixedDestinationIsAtomic(){
        val e=MidiEditor(MidiProject.blank("Mixed destinations"))
        val src=e.project.tracks.first().id
        val clip=e.createClip(src,0,480)
        e.insertNote(src,0,60,40,120,91)
        val dest=e.addChannelTrack("Mixed destination",1)
        val raw=e.project
        var id=raw.maxEventId
        e.transact{p->p.copy(tracks=p.tracks.map{t->if(t.id!=dest)t else t.copy(events=t.events+listOf(
            MidiEvent(10,++id,MidiMessage.Channel(0x91,65,91)),
            MidiEvent(20,++id,MidiMessage.Channel(0x81,65,0)),
            MidiEvent(30,++id,MidiMessage.Channel(0x92,67,90)),
            MidiEvent(40,++id,MidiMessage.Channel(0x82,67,0))))})}
        val before=e.project;val copied=MidiClipClipboard.capture(before,src,clip)
        assertThrows(IllegalArgumentException::class.java){e.pasteClip(copied,dest,960)}
        assertSame(before,e.project)
        assertArrayEquals(MidiCodec.write(before),MidiCodec.write(e.project))
    }
    @Test fun zeroContentClipIsRealAndUndoableButAutomationIsNeverPretendedToBeANoteCopy(){
        val e=MidiEditor(MidiProject.blank("Silence"));val id=e.createClip(0,0,240)
        val clip=MidiClipClipboard.capture(e.project,0,id)
        val before=e.project;val copy=e.pasteClip(clip,0,480)
        assertEquals(480L,e.project.clipsForTrack(0).single{it.id==copy}.startTick)
        assertTrue(e.project.notes().isEmpty());assertTrue(e.undo());assertSame(before,e.project)
    }
    @Test fun preserveMarkedSilencePitchAndRowsRatherThanAnchoringFirstNoteAtFinger(){
        val e=MidiEditor(MidiProject.blank("Marquee"));val second=e.addChannelTrack("Right",0)
        val n=e.insertNote(second,0,63,240,360,89);val pre=e.project
        val bounds=MidiSelectionBounds(500,120,70,55,second,0)
        val copy=MidiClipboard.capture(pre,setOf(n.onEventId),bounds=bounds)
        assertEquals(0L,copy.originTrackId);assertEquals(120L,copy.originTick);assertEquals(380L,copy.durationTicks)
        assertEquals(MidiClipboard.PreviewNote(120,240,8,1),copy.previewNotes(4).single())
        e.pasteFrame(copy,0,1000,60)
        assertTrue(exported(e.project).contains(Event(1120,0x90,68,89)))
        assertTrue(e.undo());assertSame(pre,e.project)
    }
    @Test fun unmarkedImportedPurePedalIsNeverClonedOrTargetedAsEmptyNoteClip(){
        val p=MidiProject("Imported",480,listOf(MidiTrack(0,"Notes",listOf(
            MidiEvent(0,1,MidiMessage.Channel(0x90,60,80)),MidiEvent(80,2,MidiMessage.Channel(0x80,60,0)))),
            MidiTrack(1,"Raw CC64",listOf(MidiEvent(4,3,MidiMessage.Channel(0xb0,64,93)),
                MidiEvent(120,4,MidiMessage.Channel(0xb0,64,0))))))
        val e=MidiEditor(p);val bytes=MidiCodec.write(p)
        assertEquals(1L,p.pedalLaneForTrack(1));assertFalse(p.isDedicatedPedalTrack(1))
        assertThrows(IllegalArgumentException::class.java){MidiClipClipboard.capture(p,1,0)}
        val clip=MidiClipClipboard.capture(p,0,0)
        assertThrows(IllegalArgumentException::class.java){p.validateClipPaste(clip,1,240)}
        val notes=MidiClipboard.capture(p,setOf(1))
        assertThrows(IllegalArgumentException::class.java){p.planPaste(notes,1,240)}
        assertFalse(e.canUndo);assertArrayEquals(bytes,MidiCodec.write(e.project))
    }
    @Test fun zeroLengthSourcePointNeverMovesInOppositeDirectionToResizeGesture(){
        val p=MidiProject("Grace",480,listOf(MidiTrack(0,"",listOf(
            MidiEvent(40,1,MidiMessage.Channel(0x90,57,89)),MidiEvent(40,2,MidiMessage.Channel(0x80,57,33))))))
        val e=MidiEditor(p)
        e.transformFrame(setOf(1),3,0,NoteTransform.LEFT);assertSame(p,e.project)
        e.transformFrame(setOf(1),-3,0,NoteTransform.RIGHT);assertSame(p,e.project)
        e.transformFrame(setOf(1),-3,0,NoteTransform.LEFT)
        assertEquals(listOf(Event(37,0x90,57,89),Event(40,0x80,57,33)),exported(e.project))
    }
    @Test fun selectedAudibleSliceDoesNotCopyItsDetachedUnselectedSiblingOrOverrunMarkedSilence(){
        val e=MidiEditor(MidiProject.blank("Split phrase"));val clip=e.createClip(0,0,600)
        val n=e.insertNote(0,0,62,100,420,83);e.splitClip(0,clip,240);e.moveClip(0,1,960)
        val before=e.project
        val copied=MidiClipboard.capture(before,setOf(n.onEventId),true,MidiSelectionBounds(940,1250))
        assertEquals(1,copied.size);assertEquals(310L,copied.durationTicks)
        assertEquals(MidiClipboard.PreviewNote(20,200,0,0),copied.previewNotes(4).single())
        val dest=e.addChannelTrack("Second",0)
        assertThrows(IllegalArgumentException::class.java){e.project.planPaste(copied,dest,0x0fffffffL-250)}
        e.pasteFrame(copied,dest,1800,timeline=true)
        assertEquals(listOf(100L,960L,1820L),exported(e.project).filter{it.status==0x90 && it.d1==62}.map{it.tick})
    }
}
