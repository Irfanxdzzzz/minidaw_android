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
 expect("Shared MTrks: exactly one header + two note lanes + one channel-wide CC64 lane after import"){
   val r=rows(stored);check(r.size==4){r.toString()};check(r[0].headerChannel==0);check(r[1].pedalChannel==null && r[2].pedalChannel==null && r[3].pedalChannel==0)
 }
 e.deleteTrack(first);e.deleteTrack(second)
 fun shell(p:MidiProject){
   val r=rows(p);check(r.size==2 && r[0].headerChannel==0 && r[1].pedalChannel==0) { r.toString() }
   check(p.notes().isEmpty());check(p.channelStateAt(0,30).program==41);check(p.channelStateAt(0,30).sustain==110);check(p.channelStateAt(0,160).sustain==0)
 }
 expect("Last child delete retains channel shell, instrument, original shared pedal points, no fake note row"){shell(e.project)}
 expect("Shell/no-note state survives Type1 save -> import"){shell(MidiCodec.read(MidiCodec.write(e.project)))}
 val add=e.addChannelTrack("Restored",0);e.insertNote(add,0,69,15,31,51)
 expect("Add Track to shell has one parent, one note lane, one preexisting pedal lane"){val r=rows(e.project);check(r.size==3 && r.count{it.headerChannel==0}==1 && r.any{it.id==add})}
 e.deleteChannel(0)
 expect("Delete last channel: zero visible rows AND zero on reimport; preserved hidden legal MIDI conductor"){
   check(rows(e.project).isEmpty());check(rows(MidiCodec.read(MidiCodec.write(e.project))).isEmpty());check(e.project.tracks.isNotEmpty())
 }
 val id=e.addTrack("Reopen",2,41);e.insertNote(id,2,65,23,43,99)
 expect("After zero, +Channel resurrects only requested channel no phantom CH1"){val r=rows(e.project);check(r.size==2 && r[0].headerChannel==2 && r[1].id==id)}
 val mix=MidiEditor(MidiProject.blank("Mixed"));val tid=mix.project.tracks.first().id
 mix.insertNote(tid,0,49,0,32,88);mix.insertNote(tid,3,69,80,120,75)
 expect("Mixed-channel physical SMF: independently reachable sorted headers, no duplicated MTrk/clip"){val r=rows(mix.project);check(r.mapNotNull{it.headerChannel}==listOf(0,3));check(r.count{it.id==tid}==1)}
}
}
