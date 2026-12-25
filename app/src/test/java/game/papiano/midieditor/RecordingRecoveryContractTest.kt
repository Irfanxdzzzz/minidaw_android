package game.papiano.midieditor

import game.papiano.midieditor.midi.*
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Simulate interruption on each side of the durable commit, without an Android lifecycle mock. */
class RecordingRecoveryContractTest {
    @get:Rule val temp=TemporaryFolder()
    @Test fun checkpointSurvivesReopenAndAlreadyCommittedTakeIsNotOfferedTwice() {
        val dir=temp.newFolder("recovery")
        val store=ProjectStore(dir)
        val original=store.create(MidiProject.blank("Recover"))
        val key=UUID.randomUUID().toString()
        val first=PendingChannelTake(key,0,100,400,
            listOf(NewMidiNote(0,0,66,120,180,83)),
            listOf(RecordedControl(0,0,130,64,127),RecordedControl(0,0,230,64,0)))
        store.writeTake(original.id,first)
        val latest=first.copy(endTick=900,notes=first.notes+NewMidiNote(0,0,72,500,710,112))
        store.writeTake(original.id,latest)
        assertThrows(IllegalArgumentException::class.java){store.writeTake(original.id,latest.copy(id="invalid"))}
        val reloadedStore=ProjectStore(dir)
        val prior=reloadedStore.open(original.id)
        assertTrue(prior.project.notes().isEmpty())
        val pending=checkNotNull(reloadedStore.pendingTake(prior.id,prior.committedTakeId))
        assertEquals(latest,pending)
        val editor=MidiEditor(prior.project)
        val created=checkNotNull(editor.commitChannelTake(pending.channel,pending.startTick,pending.endTick,pending.notes,pending.controls,pending.id))
        val once=editor.project
        assertNotEquals(0L,created);assertEquals(2,once.tracks.size);assertEquals(2,once.notes().size)
        assertNull(editor.commitChannelTake(pending.channel,pending.startTick,pending.endTick,pending.notes,pending.controls,pending.id))
        assertSame(once,editor.project)
        // Simulate process exit after atomic project save but before journal deletion.
        reloadedStore.save(prior.copy(project=once,committedTakeId=once.committedTakeId))
        reloadedStore.rename(prior.id,"Recovered name")
        val reopened=ProjectStore(dir)
        val finished=reopened.open(prior.id)
        assertEquals(key,finished.committedTakeId)
        assertEquals("Recovered name",finished.project.name)
        assertEquals(2,finished.project.notes().size)
        assertNull(reopened.pendingTake(prior.id,finished.committedTakeId))
        assertNull(reopened.pendingTake(prior.id,null))
        val bytes=MidiCodec.write(finished.project)
        assertFalse("Private recovery identity leaked into public MIDI",bytes.toString(Charsets.ISO_8859_1).contains(key))
        val public=MidiCodec.read(bytes)
        assertNull(public.committedTakeId);assertEquals(2,public.notes().size)
        assertEquals(1,public.controlIndex.query(0,64,130,130).size)
    }

    @Test fun newPendingTakeDoesNotGetClearedByOlderCommittedIdentityAndExplicitDiscardWorks() {
        val store=ProjectStore(temp.newFolder("next"))
        val opened=store.create(MidiProject.blank("Another"))
        val previous=UUID.randomUUID().toString()
        val next=PendingChannelTake(UUID.randomUUID().toString(),0,88,320,
            listOf(NewMidiNote(0,0,50,100,270,96)),emptyList())
        store.writeTake(opened.id,next)
        assertEquals(next,store.pendingTake(opened.id,previous))
        store.discardTake(opened.id)
        assertNull(store.pendingTake(opened.id,null))
        assertEquals(1,store.open(opened.id).project.tracks.size)
    }
    @Test fun damagedJournalCanBeQuarantinedWithoutChangingUsableProject() {
        val dir=temp.newFolder("corrupt-sidecar")
        val store=ProjectStore(dir)
        val e=MidiEditor(MidiProject.blank("Safe"))
        e.insertNote(0,0,78,120,240,90)
        val saved=store.create(e.project)
        val mdw=java.io.File(dir,"${saved.id}.mdw")
        val old=mdw.readBytes()
        val sidecar=java.io.File(dir,mdw.name+".take")
        val corrupt=byteArrayOf(0x01,0x02,0x03)
        sidecar.writeBytes(corrupt)
        assertThrows(java.io.IOException::class.java){store.pendingTake(saved.id,null)}
        store.quarantineTake(saved.id)
        assertNull(store.pendingTake(saved.id,null))
        val retained=dir.listFiles()!!.single{it.name.startsWith(sidecar.name+".corrupt-")}
        assertArrayEquals(corrupt,retained.readBytes())
        assertArrayEquals(old,mdw.readBytes())
        assertEquals(1,ProjectStore(dir).open(saved.id).project.notes().size)
    }
}
