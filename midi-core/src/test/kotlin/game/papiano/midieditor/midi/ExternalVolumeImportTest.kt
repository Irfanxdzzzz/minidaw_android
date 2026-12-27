package game.papiano.midieditor.midi

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Test

/** Synthetic controller/metadata fixtures only; checks the external-import compatibility boundary. */
class ExternalVolumeImportTest {
    private fun file(vararg body: Int): ByteArray = ByteArrayOutputStream().also { stream ->
        DataOutputStream(stream).use {
            it.writeBytes("MThd"); it.writeInt(6); it.writeShort(1); it.writeShort(1); it.writeShort(480)
            it.writeBytes("MTrk"); it.writeInt(body.size)
            body.forEach(it::writeByte)
        }
    }.toByteArray()

    private val eot = intArrayOf(0, 0xff, 0x2f, 0)
    private fun reject(bytes: ByteArray) {
        assertThrows(MidiFormatException::class.java) { MidiCodec.readImport(bytes) }
    }

    @Test fun explicitUnsignedMaximumBecomesLegalFullVolumeOnlyOnExternalImport() {
        // Include delayed CC64, legitimate FF in opaque meta payload, valid running status,
        // and both ends of the MIDI channel range; no blanket byte replacement.
        val source = file(0,0xff,0x7f,1,0xff, 0,0xb0,7,0xff, 3,7,10,
            8,0xbf,7,0xff, 0,64,87, 2,64,0, *eot)
        val original = source.clone()
        assertThrows(MidiFormatException::class.java) { MidiCodec.read(source) }
        val result = MidiCodec.readImport(source)
        assertEquals(2, result.correctedVolumeEvents)
        assertEquals("MIDI imported. Corrected 2 volume values (255 → 127).", result.notice)
        assertArrayEquals(original, source)
        val reference = MidiCodec.read(file(0,0xff,0x7f,1,0xff, 0,0xb0,7,127, 3,7,10,
            8,0xbf,7,127, 0,64,87, 2,64,0, *eot))
        assertEquals(reference, result.project)
        val exported = MidiCodec.write(result.project)
        assertEquals(reference, MidiCodec.read(exported))
        val track = MidiSystem.getSequence(ByteArrayInputStream(exported)).tracks.single()
        val actual = (0 until track.size()).mapNotNull { i ->
            val event = track[i]
            (event.message as? ShortMessage)?.let { listOf(event.tick.toInt(), it.channel, it.data1, it.data2) }
        }
        assertEquals(listOf(listOf(0,0,7,127), listOf(3,0,7,10), listOf(11,15,7,127),
            listOf(11,15,64,87), listOf(13,15,64,0)), actual)
    }

    @Test fun conformingImportUnchangedAndMessageCountAccurate() {
        val legal = file(0,0xb4,7,0, 0,7,127, *eot)
        assertEquals(MidiCodec.read(legal), MidiCodec.readImport(legal).project)
        assertEquals("MIDI imported", MidiCodec.readImport(legal).notice)
        assertEquals("MIDI imported. Corrected 1 volume value (255 → 127).",
            MidiCodec.readImport(file(0,0xb4,7,255,*eot)).notice)
    }

    @Test fun neverForgiveUnrelatedInvalidBytesOrIncompleteEvents() {
        reject(file(0,0xb0,64,0xff,*eot)) // sustain is not volume
        reject(file(0,0x90,7,0xff,*eot)) // key 7 is not CC7
        reject(file(0,0xb1,7,0x90,*eot)) // not the known full-volume encoding
        reject(file(0,0xb0,0xff,127,*eot)) // controller number is still strict
        reject(file(0,0xb0,7,0, 0,7,0xff,*eot)) // ambiguous running status
        reject(file(0,0xb0,7)) // missing CC value
        reject(file(0,0xb0,7,0xff, 0,0xff,0x2f)) // damage after a permitted repair
    }
}
