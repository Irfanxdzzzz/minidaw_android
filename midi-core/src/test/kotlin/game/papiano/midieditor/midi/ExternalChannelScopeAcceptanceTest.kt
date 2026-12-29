package game.papiano.midieditor.midi
import javax.sound.midi.*
import java.io.*
import org.junit.Test

/** Independent Oracle: create and reread SMF using JDK MIDI, not MidiCodec. */
class ExternalChannelScopeAcceptanceTest {
private fun sm(t:Track,k:Int,ch:Int,a:Int,b:Int,pos:Long){t.add(javax.sound.midi.MidiEvent(ShortMessage().apply{setMessage(k,ch,a,b)},pos))}
private fun meta(t:Track,k:Int,data:ByteArray,pos:Long){t.add(javax.sound.midi.MidiEvent(MetaMessage().apply{setMessage(k,data,data.size)},pos))}
private fun fixture(type:Int):ByteArray{
 val s=Sequence(Sequence.PPQ,480);val a=s.createTrack();val b=if(type==0)a else s.createTrack();val c=if(type==0)a else s.createTrack()
 meta(a,0x51, byteArrayOf(7,0xa1.toByte(),0x20),0);sm(a,192,0,40,0,0);sm(a,176,0,64,100,15);sm(a,176,0,64,2,240)
 sm(a,144,0,55,83,25);sm(a,128,0,55,0,65);sm(b,144,0,78,51,90);sm(b,128,0,78,0,150)
 sm(c,192,1,32,0,0);sm(c,144,1,35,64,3);sm(c,128,1,35,0,22);sm(c,176,1,64,120,12);sm(c,176,1,64,0,50)
 return ByteArrayOutputStream().also{MidiSystem.write(s,type,it)}.toByteArray()
}
private fun voices(bytes:ByteArray)=MidiSystem.getSequence(ByteArrayInputStream(bytes)).tracks.flatMap { tr-> (0 until tr.size()).mapNotNull{i->val e=tr[i];val m=e.message as? ShortMessage?:return@mapNotNull null; listOf(e.tick.toInt(),m.command,m.channel,m.data1,m.data2)} }.sortedWith(compareBy({it[0]},{it[2]},{it[1]},{it[3]},{it[4]}))
@Test fun importsDeletesAndPastesPreserveMidiWireSemantics(){
 val statuses=mutableListOf<String>()
 fun test(s:String,block:()->Unit){try{block()}catch(t:Exception){statuses+="$s: $t"}}
 for(type in listOf(0,1)) {
  val original=fixture(type)
  test("Type $type multi-instrument import preserves independent .mid parser voice/tick/controller trace"){
    val ed=MidiEditor(MidiCodec.readImport(original).project)
    check(ed.project.notes().size==3);check(ed.project.notes().map{it.channel}.toSet()==setOf(0,1));check(ed.project.notes().map{it.trackId}.toSet().size==if(type==0)1 else 3)
    check(voices(original)==voices(MidiCodec.write(ed.project)))
  }
  test("Type $type Remove Channel retains other instrument+CC64; zero musical channels survives reread, can add/undo"){
   val ed=MidiEditor(MidiCodec.readImport(original).project)
   ed.deleteChannel(0);val surviving=MidiCodec.write(ed.project);check(voices(surviving)==voices(original).filter{it[2]==1})
   ed.deleteChannel(1)
   val zero=MidiCodec.read(MidiCodec.write(ed.project));check(voices(MidiCodec.write(zero)).isEmpty());check(zero.tracks.all{it.channelNumbers.isEmpty()})
   val fresh=MidiEditor(zero);val id=fresh.addTrack("Restart",5,43);fresh.insertNote(id,5,60,0,32,55)
   val rt=MidiCodec.read(MidiCodec.write(fresh.project));check(rt.notes().single().channel==5);check(rt.channelStateAt(5,0).program==43)
   check(ed.undo());check(voices(MidiCodec.write(ed.project))==voices(surviving));check(ed.undo());check(voices(MidiCodec.write(ed.project))==voices(original))
  }
 }
 test("Delete one physical track preserves sibling notes + channel-wide Program, CC64, unrelated channel, tempo"){
   val bytes=fixture(1);val ed=MidiEditor(MidiCodec.read(bytes));val id=ed.project.notes().single{it.key==55}.trackId
   ed.deleteTrack(id);val next=MidiCodec.write(ed.project)
   check(voices(next)==voices(bytes).filterNot{it[2]==0 && it[3]==55 && (it[1]==0x80||it[1]==0x90)})
   check(MidiCodec.read(next).tempoEvents().single().microsecondsPerQuarter==500000)
   check(ed.undo());check(voices(MidiCodec.write(ed.project))==voices(bytes))
 }
 test("Arrangement clip duplicate copies notes to target channel; leaves source and shared pedal timestamps untouched"){
   val p=MidiCodec.read(fixture(1));val ed=MidiEditor(p)
   val source=p.notes().single{it.key==78}.trackId;val dest=p.notes().single{it.key==35}.trackId
   val clipboard=MidiClipClipboard.capture(p,source,p.clipsForTrack(source).single().id)
   val before=voices(MidiCodec.write(p));ed.pasteClip(clipboard,dest,4000)
   val after=voices(MidiCodec.write(ed.project));check(after.filter{it[0]<4000}==before)
   check(after.filter{it[0]>=4000}.map{it.drop(1)}==listOf(listOf(144,1,78,51),listOf(128,1,78,0)))
 }
 check(statuses.isEmpty()){statuses.toString()}
}
}
