package game.papiano.midieditor.midi

import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

class DeletionAndInstrumentTest {
    private var serial=100L
    private fun ev(t:Long,s:Int,d:Int,v:Int=0)=MidiEvent(t,serial++,MidiMessage.Channel(s,d,v))
    private fun meta(t:Long,k:Int,vararg d:Int)=MidiEvent(t,serial++,MidiMessage.Meta(k,d.toList()))
    private data class V(val tick:Long,val status:Int,val d1:Int,val d2:Int=0)
    private fun emitted(p:MidiProject):List<V>{
        val file=MidiCodec.write(p);assertEquals(1,MidiSystem.getMidiFileFormat(file.inputStream()).type)
        return MidiSystem.getSequence(file.inputStream()).tracks.flatMapIndexed{r,tr->(0 until tr.size()).mapNotNull{i->
            val e=tr[i];(e.message as? ShortMessage)?.let{Triple(e.tick,r,V(e.tick,it.status,it.data1,it.data2))}
        }}.sortedWith(compareBy<Triple<Long,Int,V>>{it.first}.thenBy{it.second}).map{it.third}
    }
    @Test fun deleteTrackRetainsSharedBankProgramVolumeSustainAndTemposWhileRemovingOnlyItsNotes(){
        val a=MidiTrack(2,"Left",listOf(meta(0,0x51,7,161,32),ev(0,0xb0,0,2),ev(0,0xb0,32,3),
            ev(0,0xc0,41),ev(0,0xb0,7,87),ev(20,0x90,48,81),ev(35,0xb0,64,111),
            ev(50,0x80,48,17),ev(140,0xb0,64,0)))
        val b=MidiTrack(3,"Right",listOf(ev(40,0x90,64,99),ev(80,0x80,64,27)))
        val c=MidiTrack(4,"Other",listOf(ev(0,0xc3,2),ev(30,0x93,66,87),ev(70,0x83,66,1)))
        val e=MidiEditor(MidiProject("Shared",480,listOf(a,b,c)));val before=e.project;val expected=emitted(before).filterNot{it.d1==48 && (it.status==0x90||it.status==0x80)}
        e.deleteTrack(2)
        assertEquals(listOf(3L,4L),e.project.tracks.map{it.id});assertEquals(expected,emitted(e.project))
        assertEquals(before.tempoEvents().map{it.tick to it.microsecondsPerQuarter},e.project.tempoEvents().map{it.tick to it.microsecondsPerQuarter})
        assertTrue(e.undo());assertSame(before,e.project)
        e.deleteChannel(0);assertEquals(emitted(before).filterNot{it.status and 15==0},emitted(e.project));assertFalse(e.project.tracks.any{0 in it.channelNumbers})
        assertTrue(e.undo());assertSame(before,e.project)
    }
    @Test fun mixedImportedChannelsSurviveAndDeletingLastChannelKeepsNeutralConductor(){
        val r=MidiTrack(8,"Mixed",listOf(meta(0,0x58,4,2,24,8),meta(0,0x20,1),
            ev(0,0xc1,1),ev(0,0xc3,3),ev(0,0x91,60,56),ev(60,0x81,60,1),
            ev(90,0x93,64,60),ev(150,0x83,64,19)))
        val e=MidiEditor(MidiProject("Mixed",480,listOf(r)));val before=e.project
        e.deleteChannel(1);assertEquals(listOf(3),e.project.tracks.single().channelNumbers);assertEquals(emitted(before).filterNot{it.status and 15==1},emitted(e.project))
        e.deleteChannel(3);assertTrue(e.project.tracks.single().channelNumbers.isEmpty());assertTrue(emitted(e.project).isEmpty());assertEquals(1,e.project.timeSignatureEvents().size)
        assertTrue(e.undo());e.addTrack("New",5,33);assertTrue(emitted(e.project).any{it.status==0xc5&&it.d1==33})
    }
    @Test fun portAndPrefixAmbiguityFailsAtomicallyButOneExplicitPortWorks(){
        fun row(id:Long,port:Int)=MidiTrack(id,"Port",listOf(meta(0,0x21,port),ev(0,0x92,60,79),ev(40,0x82,60,0)))
        val e=MidiEditor(MidiProject("Ports",480,listOf(row(2,1),row(3,2))))
        val before=e.project;assertThrows(IllegalArgumentException::class.java){e.deleteChannel(2)};assertSame(before,e.project);assertFalse(e.canUndo)
        val one=MidiEditor(MidiProject("One",480,listOf(row(4,9),row(5,9))));one.deleteChannel(2);assertTrue(emitted(one.project).isEmpty())
        val x=MidiEvent(0,serial++,MidiMessage.SysEx(0xf0,listOf(0x7e,0x7f,9,1,0xf7)))
        val pref=MidiEditor(MidiProject("Prefixed",480,listOf(MidiTrack(0,"Mixed",listOf(meta(0,0x20,2),x,ev(0,0xc2,3),ev(1,0xc4,2))))))
        val old=pref.project;assertThrows(IllegalArgumentException::class.java){pref.deleteChannel(2)};assertSame(old,pref.project);assertFalse(pref.canUndo)
        // Deleting the CH3 voice must not make a formerly unbound SysEx inherit CH4.
        val clear=MidiEditor(MidiProject("Prefix reset",480,listOf(MidiTrack(0,"Mixed",listOf(meta(0,0x20,3),
            ev(0,0xc2,3),x.copy(tick=1),ev(2,0xc3,4))))))
        assertThrows(IllegalArgumentException::class.java){clear.deleteChannel(2)};assertFalse(clear.canUndo)
    }
    @Test fun crossTrackReleaseDeletionRefusedAndScopedOwnedNotesDisappearOnlyWithTheirChannel(){
        val e=MidiEditor(MidiProject("Split",480,listOf(MidiTrack(0,"On",listOf(ev(50,0x92,60,92))),
            MidiTrack(1,"Off",listOf(ev(95,0x82,60,13))))));val before=e.project
        assertThrows(IllegalArgumentException::class.java){e.deleteTrack(0)};assertSame(before,e.project)
        val source=e.project.notes().single()
        e.pasteFrame(MidiClipboard.capture(e.project,setOf(source.onEventId)),0,980,64,ownerClipId=0)
        val parked=e.project;assertEquals(1,parked.ownedNotes.size)
        e.deleteChannel(2);assertTrue(e.project.ownedNotes.isEmpty());assertTrue(e.project.notes().isEmpty())
        assertTrue(e.undo());assertSame(parked,e.project)
    }
    @Test fun pastePlanReportsExactDestinationRowsIncludingCrossRowReleaseButNotEmptyGaps(){
        val p=MidiProject("Physical rows",480,listOf(
            MidiTrack(2,"On",listOf(ev(20,0x92,60,83))),
            MidiTrack(3,"Gap",emptyList()),
            MidiTrack(4,"Off",listOf(ev(55,0x82,60,17))),
            MidiTrack(5,"Destination",listOf(meta(0,0x20,2))),
            MidiTrack(6,"Unused gap",emptyList()),
            MidiTrack(7,"Destination release",emptyList())))
        val clipboard=MidiClipboard.capture(p,setOf(p.notes().single().onEventId))
        val plan=p.planPaste(clipboard,5,100)
        assertEquals(setOf(5L,7L),plan.destinationTrackIds)
        assertEquals(1,p.notes().size)
        assertEquals(emptyList<MidiEvent>(),p.tracks.last().events)
    }
    @Test fun retainProgramForOtherRowsEvenWhenTheOnlyRemainingUseIsAnInaudibleParkedNote(){
        val e=MidiEditor(MidiProject("Parked routing",480,listOf(
            MidiTrack(4,"A",listOf(ev(0,0xc1,41),ev(20,0x91,62,77),ev(60,0x81,62,5))),
            MidiTrack(8,"B",listOf(ev(0,0xc3,2),ev(10,0x93,63,97),ev(80,0x83,63,0))))))
        val payload=MidiClipboard.capture(e.project,setOf(e.project.notes().single{it.trackId==4L}.onEventId))
        e.pasteFrame(payload,8,300,66,ownerClipId=0);e.deleteTrack(4)
        assertFalse(e.project.playbackView().notes().any{it.key==66})
        assertTrue(emitted(e.project).contains(V(0,0xc1,41)))
        e.resizeClip(8,0,10,400)
        assertTrue(emitted(e.project).contains(V(300,0x91,66,77)))
    }
    @Test fun pickingBuiltInSendsExplicitTripleAndKeepsBothPendingAndLaterPrograms(){
        val e=MidiEditor(MidiProject("Pending",480,listOf(MidiTrack(0,"In",listOf(ev(0,0xb2,0,0),ev(0,0xb2,32,0),
            ev(0,0xc2,0),ev(0,0xb2,0,2),ev(0,0xb2,32,3),ev(0,0x92,64,81),ev(30,0x82,64,17),
            ev(600,0xc2,47),ev(600,0x92,64,88),ev(660,0x82,64,0))))))
        val original=e.project;e.setInitialGmInstrument(0,2,41)
        val voices=emitted(e.project)
        assertEquals(emitted(original).map{v->if(v.status==0xc2 && v.tick==0L)v.copy(d1=41)else v},voices)
        val selected=e.project;e.setInitialGmInstrument(0,2,41);assertSame(selected,e.project)
        assertTrue(e.undo());assertSame(original,e.project)
        val drums=MidiEditor(MidiProject("Kit",480,listOf(MidiTrack(0,"Kit",listOf(ev(0,0xc9,40),ev(20,0x99,38,99),ev(25,0x89,38,13))))))
        drums.setInitialGmInstrument(0,9,40)
        assertEquals(listOf(V(0,0xb9,0,0),V(0,0xb9,32,0),V(0,0xc9,40)),emitted(drums.project).take(3))
    }
    @Test fun globalResetStaysBeforeSelectedInitialProgramAndInheritedBankRestoredForFuturePc(){
        val syx=MidiEvent(0,serial++,MidiMessage.SysEx(0xf0,listOf(0x7e,0x7f,9,1,0xf7)))
        val e=MidiEditor(MidiProject("Reset",480,listOf(MidiTrack(0,"One",listOf(ev(0,0xb2,7,80),syx,
            ev(0,0xb2,0,2),ev(0,0xb2,32,3),ev(0,0xc2,10),ev(0,0x92,66,66),ev(99,0x82,66,1),ev(600,0xc2,50))))))
        e.setInitialGmInstrument(0,2,41)
        val ordered=MidiCodec.read(MidiCodec.write(e.project)).timeline().map{it.event.message}
        assertTrue(ordered.indexOfFirst{it is MidiMessage.SysEx}<ordered.indexOfFirst{it is MidiMessage.Channel && it.command==0xc0})
        val stream=emitted(e.project)
        val selected=stream.indexOfFirst{it.status==0xc2}
        assertEquals(listOf(V(0,0xb2,0,2),V(0,0xb2,32,3)),stream.subList(selected+1,selected+3))
        assertEquals(listOf(V(600,0xc2,50)),stream.filter{it.tick==600L})
        val r2=MidiEditor(MidiProject("Later reset",480,listOf(MidiTrack(0,"Ch",listOf(
            ev(0,0xb2,0,2),ev(0,0xb2,32,3),ev(0,0xc2,7),syx.copy(tick=500),ev(600,0xc2,47))))))
        r2.setInitialGmInstrument(0,2,41)
        // No injected bank selectors after the GM reset can override the external GM default.
        assertEquals(listOf(V(600,0xc2,47)),emitted(r2.project).filter{it.tick>=500})
    }
}
