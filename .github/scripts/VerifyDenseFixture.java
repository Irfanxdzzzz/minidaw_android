import javax.sound.midi.*;
import java.io.File;
/** Independent JDK validation of the synthetic workload, not app codec. */
class VerifyDenseFixture {
    public static void main(String[] args) throws Exception {
        File file = new File(args[0]);
        Sequence s = MidiSystem.getSequence(file);
        if (MidiSystem.getMidiFileFormat(file).getType()!=1 || s.getResolution()!=480 || s.getTracks().length!=2)
            throw new AssertionError("Wrong fixture Type/PPQ/tracks");
        for (int ch=0; ch<2; ch++) {
            Track track=s.getTracks()[ch];int ons=0,offs=0,program=-1,vol=-1,pedals=0;
            for (int i=0;i<track.size();i++) {
                MidiEvent e=track.get(i);
                if (!(e.getMessage() instanceof ShortMessage m)) continue;
                if(m.getChannel()!=ch)throw new AssertionError("Wrong channel");
                switch(m.getCommand()) {
                    case ShortMessage.NOTE_ON -> {
                        if(e.getTick()!=(ons/8)*48L || m.getData1()!=48+(ons%8)*2+ch || m.getData2()!=64+ons%55)
                            throw new AssertionError("Incorrect note timing, pitch or velocity");
                        ons++;
                    }
                    case ShortMessage.NOTE_OFF -> {
                        if(e.getTick()!=(offs/8)*48L+24 || m.getData1()!=48+(offs%8)*2+ch)
                            throw new AssertionError("Incorrect note-off timing or key");
                        offs++;
                    }
                    case ShortMessage.PROGRAM_CHANGE -> program=m.getData1();
                    case ShortMessage.CONTROL_CHANGE -> {
                        if(m.getData1()==7)vol=m.getData2();
                        if(m.getData1()==64) {
                            if((pedals==0 && (e.getTick()!=0 || m.getData2()!=95)) ||
                               (pedals==1 && (e.getTick()!=960 || m.getData2()!=0)))
                                throw new AssertionError("Wrong CC64");
                            pedals++;
                        }
                    }
                }
            }
            if(ons!=8192||offs!=8192||program!=41*ch||vol!=91+ch||pedals!=2)
                throw new AssertionError("Invalid dense fixture");
            System.out.println("Type 1, PPQ 480, channel "+(ch+1)+", "+ons+" notes, program "+program+", CC7="+vol+", CC64="+pedals);
        }
    }
}
