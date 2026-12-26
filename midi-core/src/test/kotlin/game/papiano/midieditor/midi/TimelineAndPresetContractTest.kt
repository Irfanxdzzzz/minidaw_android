package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

class TimelineAndPresetContractTest {
    private fun exportedOns(p:MidiProject):List<Pair<Int,Long>> =
        MidiSystem.getSequence(ByteArrayInputStream(MidiCodec.write(p))).tracks.flatMap { row ->
            (0 until row.size()).mapNotNull { i->
                val e=row[i];val m=e.message as? ShortMessage
                if(m?.command==ShortMessage.NOTE_ON && m.data2>0)m.data1 to e.tick else null
            }
        }
    @Test fun arrangementSnapUsesEachAudibleClipAndKeepsSourceRollUnchanged() {
        val e=MidiEditor(MidiProject.blank("Timeline quantize"))
        val b=e.addChannelTrack("Other note row",0)
        val clip=e.createClip(0,0,960);val cb=e.createClip(b,0,960)
        val a=e.insertNote(0,0,60,100,210,88);val n=e.insertNote(b,0,63,100,210,102)
        e.moveClip(0,clip,50);e.moveClip(b,cb,211)
        val before=e.project;val ids=setOf(a.onEventId,n.onEventId)
        assertEquals(listOf(60 to 150L,63 to 311L),exportedOns(before))
        e.snapFrame(ids,120,timeline=true)
        assertEquals(listOf(60 to 120L,63 to 360L),exportedOns(e.project))
        assertEquals(listOf(110L,110L),e.project.notes().map{it.endTick-it.startTick})
        assertTrue(e.undo());assertSame(before,e.project)
        e.snapFrame(ids,120) // Explicit source-domain API remains available; UI calls use the visible project grid.
        assertEquals(listOf(60 to 170L,63 to 331L),exportedOns(e.project))
    }
    @Test fun partialAndHiddenFrameEditsFailAtomicallyNotAsWholeNoteDeletes() {
        val e=MidiEditor(MidiProject.blank("Protect hidden source"))
        val c=e.createClip(0,0,480)
        val a=e.insertNote(0,0,60,10,40,100)
        val b=e.insertNote(0,0,62,100,300,100)
        e.splitClip(0,c,200)
        val split=e.project
        assertThrows(IllegalArgumentException::class.java){e.deleteFrame(setOf(a.onEventId,b.onEventId),true)}
        assertSame(split,e.project)
        assertThrows(IllegalArgumentException::class.java){e.snapFrame(setOf(a.onEventId,b.onEventId),24,true)}
        assertSame(split,e.project)
        e.deleteClip(0,1)
        val p=e.project
        assertEquals(listOf(100L to 200L),p.visibleParts(b).map{it.startTick to it.endTick})
        assertThrows(IllegalArgumentException::class.java){e.deleteFrame(setOf(b.onEventId),true)}
        assertSame(p,e.project)
        e.resizeClip(0,c,50,200)
        assertTrue(e.project.visibleParts(a).isEmpty())
        assertThrows(IllegalArgumentException::class.java){e.deleteFrame(setOf(a.onEventId),true)}
    }
    @Test fun oneBarRangeUsesAbsoluteRoundedBeatPositionsNotTruncatedBarLength() {
        val p=MidiProject("Odd PPQ",481,listOf(MidiTrack(0,"7/8",
            listOf(MidiEvent(0,0,MidiMessage.Meta(0x58,listOf(7,3,24,8)))))))
        val e=MidiEditor(p)
        e.createDefaultClip(0,0);e.createDefaultClip(0,1683);e.createDefaultClip(0,3367)
        assertEquals(listOf(0L to 1683L,1683L to 3367L,3367L to 5050L),
            e.project.clipsForTrack(0).map{it.startTick to it.endTick})
    }
    @Test fun restoreRetriggersVoicesOnOriginalPatchAndReturnsPendingBankForNextProgram() {
        fun ch(cmd:Int,d:Int,v:Int=0)=MidiMessage.Channel(cmd,d,v)
        val initial=listOf(ch(0xb0,0,4),ch(0xb0,32,3),ch(0xc0,22),ch(0x90,50,92),
            ch(0xb0,64,119),ch(0x80,50),ch(0xb0,0,6),ch(0xc0,41),
            ch(0x90,63,104),ch(0xb0,32,9),ch(0x91,72,90))
        val p=MidiProject("Preset latch",480,listOf(MidiTrack(0,"Source",
            initial.mapIndexed{i,m->MidiEvent(0,i.toLong(),m)})))
        // Both controls and the PC are on tick zero. A pending CC32 after the PC
        // affects future selection but not an existing note or current audition.
        assertEquals(6*128+3,p.controlIndex.soundingBankAt(0,0))
        assertEquals(9,p.channelStateAt(0,0).bankLsb)
        data class Attack(val ch:Int,val key:Int,val patch:Int,val bank:Int,val vel:Int)
        fun observe(seq:List<MidiMessage.Channel>):Triple<List<Attack>,List<Int>,List<Int>>{
            val bank=IntArray(16);val latched=IntArray(16);val prog=IntArray(16)
            val attacks=mutableListOf<Attack>()
            for(m in seq)when(m.command){
                0xb0->when(m.data1){0->bank[m.channel]=m.data2*128+bank[m.channel]%128
                    32->bank[m.channel]=bank[m.channel]/128*128+m.data2}
                0xc0->{prog[m.channel]=m.data1;latched[m.channel]=bank[m.channel]}
                0x90->if(m.data2>0)attacks+=Attack(m.channel,m.data1,prog[m.channel],latched[m.channel],m.data2)
            }
            return Triple(attacks,bank.toList(),latched.toList())
        }
        val restored=p.seekMessages(1)
        assertEquals(observe(initial),observe(restored))
        assertTrue(restored.indexOfFirst{it.isNoteOn && it.data1==50}<restored.indexOfFirst{it.isNoteOff && it.data1==50})
        val next=listOf(ch(0xc0,18),ch(0x90,56,99))
        assertEquals(observe(initial+next),observe(restored+next))
    }
}
