import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import javax.sound.midi.*;

/** Offline, dependency-free SMF reader independent of the Kotlin codec. Input MUST be
 * the public document exported through the running app's import → editor → export flow. */
class VerifyInteroperableMidi {
    static void equal(Object want, Object got, String where) {
        if (!want.equals(got)) throw new AssertionError(where + ": expected " + want + ", got " + got);
    }
    static String event(MidiEvent e) {
        var m = e.getMessage();
        String value;
        if (m instanceof ShortMessage s)
            value = String.format("%02x %d %d", s.getStatus(), s.getData1(), s.getData2());
        else if (m instanceof MetaMessage meta)
            value = meta.getType() == 3 ? "name " + new String(meta.getData(), StandardCharsets.US_ASCII)
                : String.format("ff%02x ", meta.getType()) + HexFormat.of().formatHex(meta.getData());
        else throw new AssertionError("Unexpected event: " + m);
        return e.getTick() + " " + value.stripTrailing();
    }
    public static void main(String[] args) throws Exception {
        File f = new File(args[0]);
        equal(1, MidiSystem.getMidiFileFormat(f).getType(), "SMF format");
        Sequence seq = MidiSystem.getSequence(f);
        equal(Sequence.PPQ, seq.getDivisionType(), "PPQ division");
        equal(480, seq.getResolution(), "PPQ");
        var want = List.of(
            List.of("0 name Conductor", "0 ff51 07a120", "0 ff58 04021808", "480 ff51 061a80", "640 ff2f"),
            List.of("0 name Viola L", "0 b2 0 0", "0 b2 32 0", "0 c2 41 0", "0 b2 7 87",
                "120 92 60 93", "200 b2 64 111", "420 82 60 47", "480 ff2f"),
            List.of("0 name Viola R", "16 92 72 101", "300 82 72 13", "425 b2 64 38", "480 b2 64 0", "480 ff2f"),
            List.of("0 name Piano", "0 b5 0 0", "0 b5 32 0", "0 c5 0 0", "160 95 48 87", "410 85 48 31",
                "600 b5 0 2", "600 b5 32 3", "600 c5 47 0", "640 ff2f"));
        equal(want.size(), seq.getTracks().length, "track count");
        for (int i=0; i<want.size(); i++) {
            Track track = seq.getTracks()[i]; var actual = new ArrayList<String>();
            for(int k=0;k<track.size();k++) actual.add(event(track.get(k)));
            equal(want.get(i), actual, "track " + i);
        }
        System.out.println("SHA256 " + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(f.toPath()))));
        System.out.println("SMF1/PPQ480; exact event/track/order match: shared-channel viola hands, separate piano, " +
            "CC64 111/38/0, CC0+32 then Program Change, velocities, releases, tempo, meter and names.");
    }
}
