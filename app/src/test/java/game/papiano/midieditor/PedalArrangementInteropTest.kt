package game.papiano.midieditor

import game.papiano.midieditor.midi.*
import java.io.ByteArrayInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The oracle reads the exported SMF using the JDK rather than MiniDAW's importer/control index. */
class PedalArrangementInteropTest {
    @get:Rule val temp=TemporaryFolder()
    private data class E(val row:Int,val tick:Long,val status:Int,val a:Int,val b:Int)
    private fun exported(p:MidiProject):List<E> {
        val seq=MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(p)))
        return seq.tracks.flatMapIndexed { i,t -> (0 until t.size()).mapNotNull {
            val ev=t[it]; val msg=ev.message as? ShortMessage ?: return@mapNotNull null
            E(i,ev.tick,msg.status,msg.data1,msg.data2)
        } }
    }
    private fun points(es:List<E>)=es.filter{it.status==0xb4 && it.a==64}.sortedBy{it.tick}.map{it.tick to it.b}
    private fun protected(es:List<E>)=es.filterNot{it.status==0xb4 && it.a==64}
    private fun fixture():MidiEditor {
        var next=0L
        fun event(t:Long,s:Int,a:Int,b:Int=0)=MidiEvent(t,next++,MidiMessage.Channel(s,a,b))
        val first=MidiTrack(20,"Keys",listOf(event(0,0xc4,41),event(0,0xb4,7,87),
            event(12,0x94,58,91),event(30,0xb4,64,93),event(55,0x84,58,44),event(175,0xb4,64,38)))
        val second=MidiTrack(31,"Second hand",listOf(event(0,0x94,73,102),event(70,0x84,73,32),
            event(90,0xb4,64,107),event(220,0xb4,64,0)))
        val third=MidiTrack(45,"Other channel",listOf(event(0,0xc8,12),event(70,0xb8,64,99),event(205,0xb8,64,0)))
        return MidiEditor(MidiProject("Pedal contract",480,listOf(first,second,third))).also{it.ensureSustainTrack(4)}
    }
    @Test fun splitRawSharedPedalMoveTrimPersistAndReopenWithoutRegeneratingNotes() {
        val ed=fixture();val baseline=exported(ed.project)
        val pedal=checkNotNull(ed.project.sustainTrackForChannel(4));val c=ed.project.clipsForTrack(pedal).single()
        val base=points(baseline)
        assertEquals(listOf(30L to 93,90L to 107,175L to 38,220L to 0),base)
        ed.splitClip(pedal,c.id,130)
        assertEquals("untouched split must not send redundant off/on",baseline,exported(ed.project))
        val r=ed.project.clipsForTrack(pedal).single{it.startTick==130L}
        ed.moveClip(pedal,r.id,430)
        val moved=exported(ed.project)
        assertEquals(listOf(30L to 93,90L to 107,130L to 0,430L to 107,475L to 38,520L to 0),points(moved))
        assertEquals(protected(baseline),protected(moved))
        assertEquals("authored raw values must keep their originating tracks",
            baseline.filter{it.status==0xb4 && it.a==64}.map{it.b to it.row}.sortedBy{it.first},
            moved.filter{it.status==0xb4 && it.a==64 && it.tick !in listOf(130L,430L)}.map{it.b to it.row}.sortedBy{it.first})
        ed.resizeClip(pedal,r.id,440,466)
        val trimmed=exported(ed.project)
        assertEquals(listOf(30L to 93,90L to 107,130L to 0,440L to 107,466L to 0),points(trimmed))
        val store=ProjectStore(temp.newFolder());val id=store.create(ed.project).id
        store.rename(id,"Round trip");val reopened=store.open(id).project
        assertEquals(trimmed,exported(reopened));assertEquals(trimmed,exported(reopened.playbackView()))
        // Re-extension after disk round trip must reveal the original half-pedal points, not synthesized ones.
        val re=MidiEditor(reopened);val rid=checkNotNull(re.project.sustainTrackForChannel(4))
        re.resizeClip(rid,r.id,430,521);assertEquals(moved,exported(re.project))
        assertTrue(ed.undo());assertEquals(moved,exported(ed.project))
        assertTrue(ed.undo());assertEquals(baseline,exported(ed.project))
    }
    @Test fun legacyClp1FileCanBeOpenedSplitResavedAndRenamedWithoutLosingItsNoteRange() {
        val folder=temp.newFolder();val dir=ProjectStore(folder);val ed=fixture()
        val id=UUID.randomUUID().toString();val smf=MidiCodec.writeSource(ed.project)
        DataOutputStream(File(folder,"$id.mdw").outputStream()).use{out->
            out.writeInt(0x4d445731);out.writeUTF("Legacy");out.writeInt(smf.size);out.write(smf)
            out.writeInt(0x434c5031);out.writeInt(1)
            listOf(17L,0L,0L,Long.MAX_VALUE,0L,300L,0L).forEach{out.writeLong(it)}
        }
        val open=dir.open(id);assertEquals(17L,open.project.clipsForTrack(0).single().id)
        val copy=MidiEditor(open.project);val p=checkNotNull(copy.project.sustainTrackForChannel(4))
        val expected=exported(copy.project);val clip=copy.project.clipsForTrack(p).single()
        copy.splitClip(p,clip.id,160);dir.save(open.copy(project=copy.project));dir.rename(id,"Renamed")
        val again=dir.open(id)
        assertEquals(expected,exported(again.project));assertEquals(2,again.project.clipsForTrack(p).size)
        assertEquals(17L,again.project.clipsForTrack(0).single().id)
    }
    @Test fun splittingAfterResetAllControllersMustNotWriteAPhantomPedalRelease() {
        val ed=fixture()
        ed.setChannelControl(ed.project.tracks.first().id,4,110L,121,0)
        val original=exported(ed.project)
        val pedal=checkNotNull(ed.project.sustainTrackForChannel(4))
        ed.splitClip(pedal,ed.project.clipsForTrack(pedal).single().id,130L)
        assertEquals("untouched split must not add an event after CC121 reset",original,exported(ed.project))
    }
    @Test fun freshPedalClipAfterHiddenTailNeverAdoptsAnImportedPointOnAnotherRow() {
        val ed=fixture();val pedal=checkNotNull(ed.project.sustainTrackForChannel(4))
        val base=ed.project.clipsForTrack(pedal).single()
        ed.resizeClip(pedal,base.id,30,60)
        ed.deleteClip(pedal,base.id)
        assertTrue(points(exported(ed.project)).isEmpty())
        ed.createDefaultClip(pedal,0)
        assertTrue("empty clip exposed deleted/trimmed source tail: ${points(exported(ed.project))}",
            points(exported(ed.project)).isEmpty())
        val st=ProjectStore(temp.newFolder());val id=st.create(ed.project).id
        assertTrue(points(exported(st.open(id).project)).isEmpty())
    }
    @Test fun directClipUsesMeterFloorGapAndOneUndo() {
        val track=MidiTrack(9,"Track",listOf(MidiEvent(0,0,MidiMessage.Meta(0x58,listOf(6,3,24,8)))))
        val e=MidiEditor(MidiProject("Accent",101,listOf(track)))
        val first=e.createDefaultClip(9,0)
        assertEquals(303L,e.project.clipsForTrack(9).single().endTick)
        e.moveClip(9,first,400)
        val before=e.project
        e.createDefaultClip(9,240,25)
        val left=e.project.clipsForTrack(9).first{it.id!=first}
        assertEquals(225L,left.startTick); assertEquals("stop before next clip",400L,left.endTick)
        val state=e.project
        assertThrows(IllegalArgumentException::class.java){e.createDefaultClip(9,246,25)}
        assertSame(state,e.project)
        assertTrue(e.undo());assertSame(before,e.project)
    }
}
