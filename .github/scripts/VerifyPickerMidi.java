import java.io.File;
import javax.sound.midi.*;
/** Independent reader for the single synthetic note entered through the installed R8 piano roll. */
class VerifyPickerMidi {
    public static void main(String[] paths) throws Exception {
        for(String path:paths) {
            File f=new File(path); if(MidiSystem.getMidiFileFormat(f).getType()!=1)throw new AssertionError("not type 1");
            Sequence s=MidiSystem.getSequence(f); int ons=0,offs=0,key=-1; long start=-1,end=-1;
            for(Track t:s.getTracks())for(int i=0;i<t.size();i++) {
                MidiEvent event=t.get(i); if(!(event.getMessage() instanceof ShortMessage m)) continue;
                if(m.getCommand()==ShortMessage.NOTE_ON && m.getData2()>0) {
                    if(m.getChannel()!=0 || m.getData2()!=100)throw new AssertionError("altered channel or velocity");
                    ons++; key=m.getData1();start=event.getTick();
                } else if(m.getCommand()==ShortMessage.NOTE_OFF || m.getCommand()==ShortMessage.NOTE_ON) {
                    if(m.getData1()!=key || m.getChannel()!=0)throw new AssertionError("unpaired note");
                    offs++;end=event.getTick();
                }
            }
            // The R8 fixture explicitly creates a one-bar clip at the start of bar 3 (4/4).
            if(ons!=1||offs!=1||start<8L*s.getResolution()||start>=12L*s.getResolution()||end<=start||
               end>12L*s.getResolution()) throw new AssertionError("invalid note count or bar-3 timing: "+ons+"/"+offs+" "+start+".."+end);
            System.out.println("type=1 ppq="+s.getResolution()+" channel=1 key="+key+" tick="+start+".."+end+" velocity=100");
        }
    }
}
