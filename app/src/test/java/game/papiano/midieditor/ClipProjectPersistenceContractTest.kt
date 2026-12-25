package game.papiano.midieditor

import game.papiano.midieditor.midi.*
import java.io.*
import java.util.UUID
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ClipProjectPersistenceContractTest {
    @get:Rule val temp=TemporaryFolder()
    private fun export(p:MidiProject)=MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(p)))
    private fun sounding(p:MidiProject):List<Pair<Long,Int>> = export(p).tracks.flatMap { t->
        (0 until t.size()).mapNotNull{ i->
            val e=t[i]; val m=e.message as? ShortMessage
            if(m!=null && m.command==0x90 && m.data2>0)e.tick to m.data1 else null
        }
    }
    @Test fun trimmedSourcesSurviveReopenRenameAndUndoEvenWhenNoLongerAudible() {
        val dir=temp.newFolder("trim")
        val store=ProjectStore(dir)
        val e=MidiEditor(MidiProject.blank("First"))
        val track=e.project.tracks.single().id
        e.insertNote(track,0,54,80,110,89);e.insertNote(track,0,63,520,690,94)
        val initial=e.project.clipsForTrack(track).single()
        e.splitClip(track,initial.id,400)
        val right=e.project.clipsForTrack(track).maxBy{it.startTick}
        e.moveClip(track,right.id,1200)
        val offered=e.project.clipsForTrack(track).first{it.id==right.id}
        e.resizeClip(track,offered.id,offered.startTick,1300)
        val clipped=e.project
        assertEquals(listOf(80L to 54),sounding(clipped))
        val oldFile=store.create(clipped)
        store.rename(oldFile.id,"New name")
        val restored=ProjectStore(dir).open(oldFile.id)
        val p=restored.project
        assertEquals("New name",p.name)
        val reopenedTrack=p.tracks.single().id
        val row=p.clipsForTrack(reopenedTrack)
        assertEquals(clipped.clipsForTrack(track).map{it.copy(trackId=reopenedTrack)},row)
        assertEquals(sounding(clipped),sounding(p))
        val fresh=MidiEditor(p)
        fresh.resizeClip(reopenedTrack,offered.id,offered.startTick,offered.endTick)
        assertEquals(listOf(80L to 54,1320L to 63),sounding(fresh.project))
        assertTrue(fresh.undo());assertEquals(sounding(clipped),sounding(fresh.project))
        assertTrue(fresh.redo());store.save(restored.copy(project=fresh.project))
        assertEquals(sounding(fresh.project),sounding(ProjectStore(dir).open(restored.id).project))
    }
    @Test fun emptyChosenRangePersistsAsEmptyValidTypeOneAndRejectsOverlap() {
        val dir=temp.newFolder("empty")
        val store=ProjectStore(dir)
        val e=MidiEditor(MidiProject.blank("Blank"))
        val row=e.addChannelTrack("Cue",0)
        assertTrue(e.project.clipsForTrack(row).isEmpty())
        val id=e.createClip(row,725,1547)
        val original=e.project
        assertThrows(IllegalArgumentException::class.java){e.createClip(row,1546,1552)}
        assertSame(original,e.project)
        val created=store.create(e.project)
        val p=ProjectStore(dir).open(created.id).project
        val t=p.tracks.single{it.name=="Cue"}.id
        val clip=p.clipsForTrack(t).single()
        assertEquals(id,clip.id);assertEquals(725,clip.startTick);assertEquals(1547,clip.endTick)
        assertTrue(p.notes().isEmpty());assertTrue(sounding(p).isEmpty())
        val midi=MidiCodec.write(p)
        assertEquals(1,MidiSystem.getMidiFileFormat(ByteArrayInputStream(midi)).type)
        assertEquals(1547L,export(p).tickLength)
        val reopened=MidiEditor(p)
        val adjacent=reopened.createClip(t,1547,1801)
        assertNotEquals(id,adjacent);assertEquals(2,reopened.project.clipsForTrack(t).size)
        assertTrue(reopened.undo());assertEquals(listOf(clip),reopened.project.clipsForTrack(t))
    }
    @Test fun legacyMdwWithoutTrailerRemainsReadableWithNoFabricatedRows() {
        val dir=temp.newFolder("legacy")
        val uid=UUID.randomUUID().toString()
        val fixture=MidiProject.blank("Legacy")
        val bytes=MidiCodec.write(fixture)
        DataOutputStream(File(dir,"$uid.mdw").outputStream()).use { out->
            out.writeInt(0x4d445731);out.writeUTF("Legacy");out.writeInt(bytes.size);out.write(bytes)
        }
        val store=ProjectStore(dir)
        val p=store.open(uid).project
        assertTrue(p.clipLayout.isEmpty());assertEquals(1,p.tracks.size)
        assertArrayEquals(bytes,MidiCodec.write(p))
        store.rename(uid,"Still usable");assertEquals("Still usable",store.open(uid).project.name)
    }
    @Test fun failedEncodingLeavesPreviousProjectBytesAndLaterRetryWorks() {
        val dir=temp.newFolder("atomic-save")
        val store=ProjectStore(dir)
        val e=MidiEditor(MidiProject.blank("Prior"))
        val saved=store.create(e.project)
        val file=File(dir,"${saved.id}.mdw")
        val prior=file.readBytes()
        val track=e.project.tracks.single()
        val corrupt=e.project.copy(tracks=listOf(track.copy(events=track.events+MidiEvent(
            0x10000000L,50L,MidiMessage.Channel(0x90,71,96)))))
        assertThrows(IllegalArgumentException::class.java){store.save(saved.copy(project=corrupt))}
        assertArrayEquals(prior,file.readBytes())
        assertTrue(store.open(saved.id).project.notes().isEmpty())
        e.createClip(track.id,0,480)
        e.insertNote(track.id,0,71,72,240,96)
        store.save(saved.copy(project=e.project))
        assertEquals(listOf(72L to 71),sounding(ProjectStore(dir).open(saved.id).project))
        assertEquals(listOf(file.name),dir.list()!!.toList())
    }
}
