package game.papiano.midieditor

import game.papiano.midieditor.midi.*
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Arrangement edge drag commits to resizeClip; an empty note clip needs no pasted note
 * to unlock free timeline space. Inspect public MIDI independently of the private model. */
class FreeSpaceClipResizeTest {
    @get:Rule val temp = TemporaryFolder()
    private data class Event(val track:Int,val tick:Long,val status:Int,val d1:Int,val d2:Int)
    private fun events(p:MidiProject):List<Event> {
        val smf=MidiCodec.write(p)
        assertEquals(1,MidiSystem.getMidiFileFormat(smf.inputStream()).type)
        return MidiSystem.getSequence(smf.inputStream()).tracks.flatMapIndexed{r,t->
            (0 until t.size()).mapNotNull { i -> val e=t[i]
                (e.message as? ShortMessage)?.let{Event(r,e.tick,it.status,it.data1,it.data2)}
            }
        }
    }

    @Test fun newSecondClipExtendsLeftUpToPreviousClipWithoutOwnershipOrOverlap() {
        val store=ProjectStore(temp.newFolder())
        val p=store.create(MidiProject.blank("Untitled"))
        val e=MidiEditor(p.project)
        e.createDefaultClip(0,0)
        val second=e.createDefaultClip(0,3840)
        val before=e.project
        val c=before.clipsForTrack(0).last()
        assertEquals(3840L,c.startTick);assertTrue(before.ownedNotes.isEmpty())
        val expected=events(before)
        // Timeline 1920..3840 is empty; its numerical source range belongs to the first clip.
        e.resizeClip(0,second,1920,c.endTick)
        assertEquals(c.copy(startTick=1920L),e.project.clipsForTrack(0).last())
        assertEquals(expected,events(e.project))
        val after=e.project
        assertThrows(IllegalArgumentException::class.java){e.resizeClip(0,second,1919,c.endTick)}
        assertSame(after,e.project)
        assertTrue(e.undo());assertSame(before,e.project);assertTrue(e.redo());assertSame(after,e.project)
        store.save(p.copy(project=after))
        val loaded=store.open(p.id).project
        assertEquals(after.clipLayout,loaded.clipLayout)
        assertArrayEquals(MidiCodec.write(after),MidiCodec.write(loaded))
    }

    @Test fun movedFirstClipCanPadBackToZeroInsertAndSplitAcrossSignedSource() {
        val e=MidiEditor(MidiProject.blank("Moved"))
        val id=e.createDefaultClip(0,0)
        e.moveClip(0,id,1920)
        val before=e.project;val c=before.clipsForTrack(0).single()
        e.resizeClip(0,id,0,c.endTick)
        assertEquals(c.copy(startTick=0),e.project.clipsForTrack(0).single())
        val atZero=e.project
        assertThrows(IllegalArgumentException::class.java){e.resizeClip(0,id,-1,c.endTick)}
        assertSame(atZero,e.project)
        e.insertNote(0,0,61,-1800,-1560,103,ownerClipId=id)
        val expected=listOf(Event(0,120,0x90,61,103),Event(0,360,0x80,61,0))
        fun notes(p:MidiProject)=events(p).filter{it.status ushr 4 in 8..9}
        assertEquals(expected,notes(e.project))
        val store=ProjectStore(temp.newFolder())
        val save=store.create(e.project)
        val restored=MidiEditor(store.open(save.id).project)
        assertEquals(expected,notes(restored.project))
        restored.splitClip(0,id,240)
        assertEquals(expected,notes(restored.project)) // one attack, not two
        val right=restored.project.clipsForTrack(0).last()
        restored.deleteClip(0,right.id)
        assertEquals(expected.dropLast(1)+Event(0,240,0x80,61,0),notes(restored.project))
        assertTrue(restored.undo());assertEquals(expected,notes(restored.project))
    }

    @Test fun rightExtensionDoesNotBorrowMovedSplitSiblingsRawNotesOrPedal() {
        val t=MidiTrack(0,"Piano",listOf(
            MidiEvent(0,1,MidiMessage.Channel(0x90,60,90)),MidiEvent(240,2,MidiMessage.Channel(0x80,60,37)),
            MidiEvent(560,3,MidiMessage.Channel(0x90,65,72)),MidiEvent(720,4,MidiMessage.Channel(0x80,65,23)),
            MidiEvent(960,5,MidiMessage.Meta(0x2f,emptyList()))))
        val pedal=MidiTrack(1,"Pedal",listOf(
            MidiEvent(40,6,MidiMessage.Channel(0xb0,64,99)),MidiEvent(700,7,MidiMessage.Channel(0xb0,64,0))))
        val e=MidiEditor(MidiProject("Imported",480,listOf(t,pedal)))
        e.splitClip(0,0,480)
        val right=e.project.clipsForTrack(0).last()
        e.moveClip(0,right.id,1440)
        val before=e.project;val wire=events(before)
        e.resizeClip(0,0,0,1440)
        assertEquals(wire,events(e.project));assertSame(t,e.project.tracks[0]);assertSame(pedal,e.project.tracks[1])
        assertEquals(listOf(60),e.project.visibleClipNotes(0,0).map{it.key})
        assertEquals(listOf(65),e.project.visibleClipNotes(0,right.id).map{it.key})
        val copied=MidiClipClipboard.capture(e.project,0,0)
        assertEquals(1440L,copied.durationTicks)
        val dest=e.addTrack("Destination",1,40)
        val pasted=e.pasteClip(copied,dest,1920)
        assertEquals(listOf(60),e.project.visibleClipNotes(dest,pasted).map{it.key})
        assertTrue(e.undo())
        val moved=e.moveClipToTrack(0,0,dest,1920)
        assertEquals(listOf(60),e.project.visibleClipNotes(dest,moved).map{it.key})
        assertEquals(listOf(65),e.project.visibleClipNotes(0,right.id).map{it.key})
        assertEquals(wire.filter{it.status==0xb0 && it.d1==64},
            events(e.project).filter{it.status==0xb0 && it.d1==64})
    }

    @Test fun paddingRecordedTakeDoesNotMoveThePedalCarryOrHoldIntoEmptySpace() {
        val e=MidiEditor(MidiProject.blank("Take"))
        val t=e.commitChannelTake(0,0,960,listOf(NewMidiNote(0,0,60,40,90,91)),
            listOf(RecordedControl(0,0,100,64,107),RecordedControl(0,0,800,64,0)))!!
        e.splitClip(t,0,480)
        val r=e.project.clipsForTrack(t).last()
        e.moveClip(t,r.id,1440)
        val original=e.project
        val wireBefore=MidiCodec.write(original)
        fun pedal()=events(e.project).filter{it.status==0xb0 && it.d1==64}.map{it.tick to it.d2}
        val expected=listOf(100L to 107,480L to 0,1440L to 107,1760L to 0)
        assertEquals(expected,pedal())
        e.resizeClip(t,0,0,720)
        e.resizeClip(t,r.id,1200,1920)
        assertEquals(expected,pedal())
        assertSame(original.tracks,e.project.tracks) // only the private clip layout changes
        assertArrayEquals(wireBefore,MidiCodec.write(e.project))
        assertEquals(events(MidiCodec.read(wireBefore,"Before")),
            events(MidiCodec.read(MidiCodec.write(e.project),"After")))
        assertTrue(e.undo());assertTrue(e.undo());assertSame(original,e.project)
        assertTrue(e.redo());assertTrue(e.redo());assertArrayEquals(wireBefore,MidiCodec.write(e.project))
    }

    @Test fun dedicatedPedalStillCannotClaimSiblingAutomationSource() {
        val e=MidiEditor(MidiProject.blank("Pedal"))
        val p=e.ensureSustainTrack(0)
        val first=e.createDefaultClip(p,0);e.createDefaultClip(p,3840)
        e.moveClip(p,first,1920)
        val before=e.project
        assertThrows(IllegalArgumentException::class.java){e.resizeClip(p,first,0,3840)}
        assertSame(before,e.project)
    }
}
