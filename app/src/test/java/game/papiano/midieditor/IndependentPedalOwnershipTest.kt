package game.papiano.midieditor

import game.papiano.midieditor.midi.*
import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Regression contracts from actual independent SMF exports. The oracle uses the JDK parser,
 * not MiniDAW's control index, which previously agreed with a broken source-only view.
 */
class IndependentPedalOwnershipTest {
    @get:Rule val temp=TemporaryFolder()

    private data class Event(val track:Int,val tick:Long,val status:Int,val first:Int,val second:Int)
    private fun inspect(p:MidiProject,source:Boolean=false):List<Event> {
        val bytes=if(source)MidiCodec.writeSource(p) else MidiCodec.write(p)
        assertEquals("Always format 1",1,MidiSystem.getMidiFileFormat(ByteArrayInputStream(bytes)).type)
        return MidiSystem.getSequence(ByteArrayInputStream(bytes)).tracks.flatMapIndexed { i,row ->
            (0 until row.size()).mapNotNull { j ->
                val e=row[j]; val m=e.message as? ShortMessage ?: return@mapNotNull null
                Event(i,e.tick,m.status,m.data1,m.data2)
            }
        }
    }
    private fun pedal(wire:List<Event>,channel:Int=0)=wire.filter {
        it.status==(0xb0 or channel)&&it.first==64
    }.sortedBy{it.tick}.map{it.tick to it.second}
    private fun noteTicks(wire:List<Event>,key:Int)=wire.filter{
        it.status ushr 4 in 8..9 && it.first==key
    }.map{it.tick}.sorted()
    private fun reopen(p:MidiProject):MidiProject {
        val store=ProjectStore(temp.newFolder())
        val opened=store.create(p)
        return store.open(opened.id).project
    }

    private fun twoSourceRows():MidiProject {
        var id=0L
        fun track(tid:Long,name:String,points:List<Pair<Long,Int>>)=MidiTrack(tid,name,
            listOf(MidiEvent(0,id++,MidiMessage.Meta(3,name.map{it.code})))+
            points.map{(tick,value)->MidiEvent(tick,id++,MidiMessage.Channel(0xb0,64,value))})
        return MidiProject("Two imported CC64 sources",480,listOf(
            track(10,"Source A",listOf(100L to 100,200L to 0)),
            track(20,"Source B",listOf(300L to 105,400L to 0))))
    }

    @Test fun twoPureImportedPedalTracksRetainSourceRowsButDoNotPermitPhantomClipEdits() {
        val original=twoSourceRows()
        val ed=MidiEditor(original)
        val canonical=checkNotNull(original.sustainTrackForChannel(0))
        val alias=original.tracks.single{it.id!=canonical}.id
        val originalWire=inspect(original)
        assertEquals(canonical,original.pedalLaneForTrack(alias))
        assertNull("Only the canonical row is independently editable",original.sustainChannelForTrack(alias))
        try {
            val clip=ed.createDefaultClip(alias,480)
            ed.moveClip(alias,clip,2400)
            val candidate=inspect(ed.project)
            assertNotEquals("An accepted visible pedal edit may not be a source-only phantom",originalWire,candidate)
            assertTrue(ed.undo())
        } catch (_:IllegalArgumentException) {
            assertSame("Rejected alias edit is atomic",original,ed.project)
            assertFalse(ed.canUndo)
        }
        // The legitimate canonical row controls both origins while the source tracks stay separate.
        val real=MidiEditor(original)
        val c=real.project.clipsForTrack(canonical).single()
        real.moveClip(canonical,c.id,1000)
        val wire=inspect(real.project)
        assertEquals(listOf(1000L to 100,1100L to 0,1200L to 105,1300L to 0),pedal(wire))
        val originalTracks=originalWire.filter{it.first==64}.map{it.second to it.track}.sortedBy{it.first}
        val movedTracks=wire.filter{it.first==64}.map{it.second to it.track}.sortedBy{it.first}
        assertEquals(originalTracks,movedTracks)
        val disk=reopen(real.project)
        assertEquals(wire,inspect(disk))
        assertEquals(2,disk.tracks.size)
        val diskCanonical=checkNotNull(disk.sustainTrackForChannel(0))
        assertEquals(diskCanonical,disk.pedalLaneForTrack(disk.tracks.single{it.id!=diskCanonical}.id))
        assertTrue(real.undo())
        assertEquals(originalWire,inspect(real.project))
    }

    @Test fun changingChannelVolumeCannotSilentlyDiscardAuthoredPedalArrangement() {
        val original=twoSourceRows().let{it.copy(tracks=it.tracks.take(1))}
        val ed=MidiEditor(original)
        val canonical=checkNotNull(ed.project.sustainTrackForChannel(0))
        ed.moveClip(canonical,ed.project.clipsForTrack(canonical).single().id,400)
        val p=pedal(inspect(ed.project))
        assertEquals(listOf(400L to 100,500L to 0),p)
        ed.setChannelControl(canonical,0,1,7,111)
        val edited=inspect(ed.project)
        assertEquals("CC7 must not revert the edited CC64 coordinates",p,pedal(edited))
        assertEquals(listOf(1L to 111),edited.filter{it.status==0xb0 && it.first==7}.map{it.tick to it.second})
        assertEquals(canonical,ed.project.sustainTrackForChannel(0))
        val disk=reopen(ed.project)
        assertNotNull(disk.sustainTrackForChannel(0))
        assertEquals(edited,inspect(disk))
        assertTrue(ed.undo());assertEquals(p,pedal(inspect(ed.project)))
        assertTrue(ed.redo());assertEquals(edited,inspect(ed.project))
    }

    private fun takeWithPedal():Pair<MidiEditor,Long> {
        val ed=MidiEditor(MidiProject.blank("Take owner"))
        val home=ed.project.tracks.first().id
        val take=checkNotNull(ed.commitChannelTake(0,0,400,
            listOf(NewMidiNote(home,0,61,150,230,78)),
            listOf(RecordedControl(home,0,100,64,98),RecordedControl(home,0,400,64,0))))
        return ed to take
    }
    @Test fun recordedPedalFollowsNoteClipMoveDeleteUndoAndDiskIncludingOffAtRightEndpoint() {
        val (ed,take)=takeWithPedal()
        val before=inspect(ed.project)
        assertEquals(listOf(100L to 98,400L to 0),pedal(before))
        ed.moveClip(take,0,1920)
        val moved=inspect(ed.project)
        assertEquals(listOf(2070L,2150L),noteTicks(moved,61))
        assertEquals("Final OFF at exclusive take end must move exactly once",listOf(2020L to 98,2320L to 0),pedal(moved))
        val disk=reopen(ed.project)
        assertEquals(moved,inspect(disk))
        val persisted=MidiEditor(disk)
        val diskTake=persisted.project.tracks.single{it.name.startsWith("Take ")}.id
        persisted.deleteClip(diskTake,0)
        assertTrue(pedal(inspect(persisted.project)).isEmpty())
        assertTrue(noteTicks(inspect(persisted.project),61).isEmpty())
        assertEquals(inspect(persisted.project),inspect(reopen(persisted.project)))
        assertTrue(persisted.undo());assertEquals(moved,inspect(persisted.project))
        ed.deleteClip(take,0);assertTrue(pedal(inspect(ed.project)).isEmpty())
        assertTrue(ed.undo());assertEquals(moved,inspect(ed.project))
        assertTrue(ed.undo());assertEquals(before,inspect(ed.project))
    }
    @Test fun contiguousTakeSplitIsNeutralAndSeparatedPartRestoresPedalState() {
        val (ed,take)=takeWithPedal()
        val untouched=inspect(ed.project)
        ed.splitClip(take,0,200)
        assertEquals("An untouched split cannot inject a new attack or pedal-up/down pulse",untouched,inspect(ed.project))
        val right=ed.project.clipsForTrack(take).single{it.startTick==200L}
        ed.moveClip(take,right.id,800)
        val moved=inspect(ed.project)
        assertEquals(listOf(100L to 98,200L to 0,800L to 98,1000L to 0),pedal(moved))
        assertEquals(listOf(150L,200L,800L,830L),noteTicks(moved,61))
        assertEquals(moved,inspect(reopen(ed.project)))
        assertTrue(ed.undo());assertEquals(untouched,inspect(ed.project))
    }
    @Test fun recordingAtSameTickOverridesOnlyAudiblyAndDeletingRestoresUnderlyingChannelControl() {
        val ed=MidiEditor(MidiProject.blank("Collision"))
        val home=ed.project.tracks.first().id
        // Independent channel automation must survive the take's later move or deletion.
        ed.setChannelControl(home,0,100,64,110)
        ed.setChannelControl(home,0,400,64,0)
        val backing=pedal(inspect(ed.project))
        val take=checkNotNull(ed.commitChannelTake(0,0,400,
            listOf(NewMidiNote(home,0,61,150,230,78)),
            listOf(RecordedControl(home,0,100,64,98),RecordedControl(home,0,400,64,0))))
        val raw=inspect(ed.project,source=true)
        assertTrue("Record must not destructively replace original CC64 backing",
            raw.any{it.track==0 && it.tick==100L && it.status==0xb0 && it.first==64 && it.second==110})
        assertEquals("Only the effective newest take point is emitted per colliding timestamp",
            listOf(100L to 98,400L to 0),pedal(inspect(ed.project)))
        ed.moveClip(take,0,1920)
        val moved=inspect(ed.project)
        assertEquals(backing+listOf(2020L to 98,2320L to 0),pedal(moved))
        assertEquals(moved,inspect(reopen(ed.project)))
        assertTrue(ed.undo())
        ed.deleteClip(take,0)
        assertEquals(backing,pedal(inspect(ed.project)))
        assertEquals(backing,pedal(inspect(reopen(ed.project))))
    }
    @Test fun recordingCollisionUsesAudibleTimelineNotShiftedPedalSourceCoordinates() {
        val input=twoSourceRows().let{it.copy(tracks=it.tracks.take(1))}
        val ed=MidiEditor(input)
        val canonical=checkNotNull(ed.project.sustainTrackForChannel(0))
        ed.moveClip(canonical,0,1000)
        val baseline=pedal(inspect(ed.project))
        assertEquals(listOf(1000L to 100,1100L to 0),baseline)
        val take=checkNotNull(ed.commitChannelTake(0,900,1200,
            listOf(NewMidiNote(canonical,0,61,1015,1060,78)),
            listOf(RecordedControl(canonical,0,1000,64,97),RecordedControl(canonical,0,1100,64,0))))
        assertEquals(listOf(1000L to 97,1100L to 0),pedal(inspect(ed.project)))
        assertTrue(inspect(ed.project,source=true).any{it.tick==100L&&it.first==64&&it.second==100})
        ed.deleteClip(take,0)
        assertEquals(baseline,pedal(inspect(ed.project)))
        assertEquals(inspect(ed.project),inspect(reopen(ed.project)))
    }
}
