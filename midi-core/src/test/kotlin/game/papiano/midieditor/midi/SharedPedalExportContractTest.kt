package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import javax.sound.midi.MetaMessage
import org.junit.Assert.*
import org.junit.Test

class SharedPedalExportContractTest {
    private data class Raw(val name:String,val tick:Long,val st:Int,val a:Int,val b:Int)
    private fun read(p:MidiProject):List<Raw> {
        val seq=MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(p)))
        return seq.tracks.flatMap { t->
            val events=(0 until t.size()).map { t[it] }
            val name=events.mapNotNull { it.message as? MetaMessage }.firstOrNull { it.type==3 }?.data?.toString(Charsets.UTF_8)?:""
            events.mapNotNull { e-> val m=e.message as? ShortMessage
                m?.let { Raw(name,e.tick,m.status,m.data1,m.data2) } }
        }
    }
    private fun fixture():MidiProject {
        var id=0L
        fun tr(tid:Long,n:String, vararg e:Pair<Long,MidiMessage>)=MidiTrack(tid,n,
            listOf(MidiEvent(0,id++,MidiMessage.Meta(3,n.map{it.code})))+e.map { MidiEvent(it.first,id++,it.second) })
        fun ch(s:Int,a:Int,b:Int=0)=MidiMessage.Channel(s,a,b)
        return MidiProject("Shared pedal",480,listOf(
            tr(1,"Keys",0L to ch(0xc4,44),0L to ch(0xb4,7,92),10L to ch(0x94,52,91),
                120L to ch(0xb4,64,93),180L to ch(0x84,52,35),360L to ch(0xb4,64,0)),
            tr(7,"Other",0L to ch(0xc7,16),60L to ch(0xb7,64,104),280L to ch(0xb7,64,0))))
    }
    @Test fun sharedRowsDoNotCloneProgramsOrPedalAndMovedNoteExistsExactlyOnce() {
        val input=fixture()
        val original=read(input)
        val first=input.tracks.first().id
        val editor=MidiEditor(input)
        assertNull(input.sustainTrackForChannel(4))
        val newA=editor.addChannelTrack("Upper",4)
        val newB=editor.addChannelTrack("Lower",4)
        val pedal=editor.ensureSustainTrack(4)
        assertEquals(pedal,editor.ensureSustainTrack(4))
        assertEquals(5,editor.project.tracks.size)
        assertEquals(4,editor.project.sustainChannelForTrack(pedal))
        assertEquals(original,read(editor.project))
        editor.insertNote(newA,4,64,140,210,73)
        editor.insertNote(newB,4,71,230,355,118)
        val old=editor.project.notes().single{it.trackId==first}
        editor.transformFrame(setOf(old.onEventId),40L,2,false)
        val notes=read(editor.project).filter { it.st ushr 4 in 8..9 }
        assertEquals(3,notes.count{it.st ushr 4==9 && it.b>0})
        assertEquals(3,notes.count{it.st ushr 4==8 || (it.st ushr 4==9 && it.b==0)})
        assertEquals(listOf(Raw("Keys",50,0x94,54,91),Raw("Keys",220,0x84,54,35)),notes.filter{it.name=="Keys"})
        assertFalse(notes.any { it.a==52 || it.tick==10L || it.tick==180L })
        val imported=editor.project.controlIndex.query(4,64,120,120).single()
        editor.moveControlPoint(imported.trackId,imported.event.id,160,107)
        editor.setChannelControl(pedal,4,260,64,42)
        editor.setChannelControl(newB,4,260,64,55)
        val all=read(editor.project)
        val cc=all.filter{it.st==0xb4 && it.a==64}.sortedBy{it.tick}
        assertEquals(listOf(160L to 107,260L to 55,360L to 0),cc.map{it.tick to it.b})
        assertEquals("Keys",cc.first().name);assertEquals("Keys",cc.last().name)
        assertEquals(original.filter{it.st==0xb7 || it.st==0xc7},all.filter{it.st==0xb7 || it.st==0xc7})
        assertEquals(original.filter{it.st==0xc4 || it.st==0xb4 && it.a==7},all.filter{it.st==0xc4 || it.st==0xb4 && it.a==7})
        val importedAgain=MidiCodec.read(MidiCodec.write(editor.project),"Round trip")
        assertEquals(all,read(importedAgain))
        val reopened=MidiEditor(importedAgain)
        val count=reopened.project.tracks.size
        reopened.ensureSustainTrack(4)
        assertEquals(count,reopened.project.tracks.size)
        val mid=editor.project.controlIndex.query(4,64,260,260).single()
        editor.deleteControlPoint(mid.trackId,mid.event.id)
        assertEquals(listOf(160L,360L),read(editor.project).filter{it.st==0xb4&&it.a==64}.map{it.tick}.sorted())
        assertTrue(editor.undo());assertEquals(all,read(editor.project))
    }
    @Test fun eachNonemptyRecordingCreatesOneUndoableTrackAndEmptyStopLeavesNoHistory() {
        val initial=fixture();val editor=MidiEditor(initial)
        val original=read(initial)
        val sourceTrack=initial.tracks.first().id
        val noTake=editor.commitChannelTake(4,440,799,emptyList(),emptyList())
        assertNull(noTake);assertSame(initial,editor.project);assertFalse(editor.canUndo)
        val take1=checkNotNull(editor.commitChannelTake(4,440,799,
            listOf(NewMidiNote(sourceTrack,4,73,499,614,89)),
            listOf(RecordedControl(sourceTrack,4,474,64,100),RecordedControl(sourceTrack,4,650,64,0))))
        assertEquals(3,editor.project.tracks.size)
        val after1=editor.project;val exported1=read(after1)
        assertEquals(original,exported1.filter{it.name=="Keys"||it.name=="Other"}.filter{it.tick !in listOf(474L,650L)})
        val newName1=after1.tracks.single{it.id==take1}.name
        assertEquals(listOf(499L to 73),exported1.filter{it.name==newName1 && it.st==0x94 && it.b>0}.map{it.tick to it.a})
        assertEquals(listOf(614L),exported1.filter{it.name==newName1 && it.st==0x84}.map{it.tick})
        assertEquals(listOf(120L to 93,360L to 0,474L to 100,650L to 0),
            exported1.filter{it.st==0xb4 && it.a==64}.sortedBy{it.tick}.map{it.tick to it.b})
        val take2=checkNotNull(editor.commitChannelTake(4,400,900,
            listOf(NewMidiNote(sourceTrack,4,67,490,680,116)),emptyList()))
        assertNotEquals(take1,take2);assertEquals(4,editor.project.tracks.size)
        val after2=read(editor.project)
        val newName2=editor.project.tracks.single{it.id==take2}.name
        assertNotEquals(newName1,newName2)
        assertEquals(exported1,after2.filter{it.name!=newName2})
        assertEquals(listOf(490L to 67),after2.filter{it.name==newName2&&it.st==0x94&&it.b>0}.map{it.tick to it.a})
        assertEquals(listOf(680L),after2.filter{it.name==newName2&&it.st==0x84}.map{it.tick})
        assertEquals(original.filter{it.st ushr 4==12},after2.filter{it.st ushr 4==12})
        assertTrue(editor.undo());assertSame(after1,editor.project)
        assertTrue(editor.undo());assertSame(initial,editor.project);assertFalse(editor.canUndo)
        assertTrue(editor.redo());assertTrue(editor.redo());assertEquals(after2,read(editor.project))
    }
}
