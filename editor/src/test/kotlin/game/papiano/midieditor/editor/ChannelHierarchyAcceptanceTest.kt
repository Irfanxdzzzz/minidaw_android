package game.papiano.midieditor.editor
import game.papiano.midieditor.midi.*
import org.junit.Test

class ChannelHierarchyAcceptanceTest {
private fun rows(p:MidiProject)=arrangementDisplayRows(p,arrangementLanes(p))
private fun expect(label:String,b:()->Unit){try{b()}catch(e:Exception){throw AssertionError(label,e)}}
@Test fun fromSharedTracksThroughLastChannelDeletionAndRecovery(){
 val e=MidiEditor(MidiProject.blank("Editor QA"));val first=e.project.tracks.first().id
 val second=e.addChannelTrack("Second",0);e.setProgram(first,0,0,41);e.insertNote(first,0,61,4,135,73)
 e.insertNote(second,0,65,33,129,85);e.setBackingPedalPoint(first,0,10,110);e.setBackingPedalPoint(first,0,160,0)
 val stored=MidiCodec.read(MidiCodec.write(e.project))
 expect("Shared MTrks: first note row owns CH, then sibling, then one channel-wide CC64 lane after import"){
   val r=rows(stored);check(r.size==3){r.toString()};check(r.map{it.headerChannel}==listOf(0,null,null));check(r.map{it.pedalChannel}==listOf(null,null,0));check(r.take(2).map{it.id}==stored.tracks.filter{it.events.any{ev->(ev.message as? MidiMessage.Channel)?.isNoteOn==true}}.map{it.id})
 }
 e.deleteTrack(first);e.deleteTrack(second)
 fun shell(p:MidiProject){
   val r=rows(p);check(r.size==2 && r[0].headerChannel==0 && r[1].pedalChannel==0) { r.toString() }
   check(p.notes().isEmpty());check(p.channelStateAt(0,30).program==41);check(p.channelStateAt(0,30).sustain==110);check(p.channelStateAt(0,160).sustain==0)
 }
 expect("Last child delete retains channel shell, instrument, original shared pedal points, no fake note row"){shell(e.project)}
 expect("Shell/no-note state survives Type1 save -> import"){shell(MidiCodec.read(MidiCodec.write(e.project)))}
 val add=e.addChannelTrack("Restored",0);e.insertNote(add,0,69,15,31,51)
 expect("Add Track to shell has one parent, one note lane, one preexisting pedal lane"){val r=rows(e.project);check(r.size==2 && r[0].headerChannel==0 && r[0].id==add && r[1].pedalChannel==0)}
 e.deleteChannel(0)
 expect("Delete last channel: zero visible rows AND zero on reimport; preserved hidden legal MIDI conductor"){
   check(rows(e.project).isEmpty());check(rows(MidiCodec.read(MidiCodec.write(e.project))).isEmpty());check(e.project.tracks.isNotEmpty())
 }
 val id=e.addTrack("Reopen",2,41);e.insertNote(id,2,65,23,43,99)
 expect("After zero, +Channel resurrects only requested channel no phantom CH1"){val r=rows(e.project);check(r.size==1 && r.single().headerChannel==2 && r.single().id==id)}
 val mix=MidiEditor(MidiProject.blank("Mixed"));val tid=mix.project.tracks.first().id
 mix.insertNote(tid,0,49,0,32,88);mix.insertNote(tid,3,69,80,120,75)
 expect("Mixed-channel physical SMF: independently reachable sorted headers, no duplicated MTrk/clip"){val r=rows(mix.project);check(r.mapNotNull{it.headerChannel}==listOf(0,3));check(r.count{it.id==tid}==1)}
}

@Test fun sharedVisualRowCannotMergePhysicalTracksOrRewriteMidiControlOwnership(){
 val e=MidiEditor(MidiProject.blank("Independent standard decoder"));val piano=e.project.tracks.first().id
 val lower=e.addChannelTrack("Lower hand",0);val bass=e.addTrack("Bass",3,34)
 e.insertNote(piano,0,72,100,430,96);e.insertNote(lower,0,48,210,600,58)
 e.insertNote(bass,3,40,10,240,71)
 e.setBackingPedalPoint(piano,0,110,112);e.setBackingPedalPoint(piano,0,482,0)
 e.moveTrack(bass,0)
 val rendered=rows(e.project)
 check(rendered.mapNotNull{it.headerChannel}==listOf(0,3))
 check(rendered.count{it.id==piano}==1 && rendered.count{it.id==lower}==1 && rendered.count{it.id==bass}==1)
 fun inspect(p:MidiProject):Pair<List<List<Int>>,List<Triple<Int,Long,Int>>>{
   val bytes=MidiCodec.write(p)
   val format=javax.sound.midi.MidiSystem.getMidiFileFormat(java.io.ByteArrayInputStream(bytes))
   check(format.type==1)
   val seq=javax.sound.midi.MidiSystem.getSequence(java.io.ByteArrayInputStream(bytes))
   val keys=mutableListOf<List<Int>>();val pedal=mutableListOf<Triple<Int,Long,Int>>()
   for(track in seq.tracks){
     val notes=mutableListOf<Int>()
     for(i in 0 until track.size()){
       val ev=track.get(i);val msg=ev.message as? javax.sound.midi.ShortMessage?:continue
       if(msg.command==0x90 && msg.data2>0)notes+=msg.channel*128+msg.data1
       if(msg.command==0xb0 && msg.data1==64)pedal+=Triple(msg.channel,ev.tick,msg.data2)
     }
     if(notes.isNotEmpty())keys+=notes
   }
   return keys to pedal.sortedBy{it.second}
 }
 val expectedPedal=listOf(Triple(0,110L,112),Triple(0,482L,0))
 check(inspect(e.project)==(listOf(listOf(3*128+40),listOf(72),listOf(48)) to expectedPedal))
 e.deleteTrack(lower)
 check(inspect(e.project)==(listOf(listOf(3*128+40),listOf(72)) to expectedPedal))
 e.deleteChannel(3)
 check(inspect(e.project)==(listOf(listOf(72)) to expectedPedal))
}
}
