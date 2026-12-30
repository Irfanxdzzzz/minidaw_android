package game.papiano.midieditor

import game.papiano.midieditor.midi.MidiEditor
import game.papiano.midieditor.midi.MidiProject
import java.io.File
import javax.sound.midi.MidiSystem
import javax.sound.midi.ShortMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StagedMidiExportsTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun exactSnapshotSurvivesFreshOwnerLaterEditAndCancellationOfAnotherRequest() {
        val dir = temp.newFolder("exports")
        val store = StagedMidiExports(dir)
        val edit = MidiEditor(MidiProject.blank("Take A"))
        val track = edit.project.tracks.first().id
        edit.setProgram(track, 4, 0, 41)
        edit.insertNote(track, 4, 70, 120, 600, 98)
        edit.setControl(track, 4, 130, 64, 108)
        val original = store.prepare(edit.project)
        edit.insertNote(track, 4, 72, 900, 1280, 77)
        val newer = store.prepare(edit.project)
        assertNotEquals(original.token, newer.token)
        assertEquals("Take A.mid", original.fileName)
        val reopened = StagedMidiExports(dir)
        reopened.discard(newer.token)
        val events = reopened.open(original.token).use { input ->
            val sequence = MidiSystem.getSequence(input.buffered())
            sequence.tracks.flatMap { t -> (0 until t.size()).mapNotNull { i ->
                val e=t[i]; (e.message as? ShortMessage)?.let { listOf(e.tick,it.command.toLong(),it.channel.toLong(),it.data1.toLong(),it.data2.toLong()) }
            } }
        }
        assertEquals(listOf(listOf(120L,144L,4L,70L,98L)),events.filter { it[1]==144L && it[4]>0 })
        assertTrue(events.any { it.take(4)==listOf(600L,128L,4L,70L) })
        assertTrue(events.contains(listOf(130L,176L,4L,64L,108L)))
        assertTrue(runCatching { reopened.open(newer.token).close() }.isFailure)
        assertTrue(runCatching { reopened.open("../outside.mid").close() }.isFailure)
        reopened.discard(original.token)
        assertEquals(0,dir.listFiles()!!.size)
    }

    @Test fun untouchedDefaultTitleAndRenamedProjectProduceIdenticalReadableMidi() {
        val dir=temp.newFolder("untouched-default")
        val store=StagedMidiExports(dir)
        val editor=MidiEditor(MidiProject.blank("Untitled"))
        val id=editor.project.tracks.first().id
        editor.createClip(id,3840L,5760L)
        editor.insertNote(id,0,61,4800L,5040L,100)
        val original=store.prepare(editor.project)
        assertEquals("Untitled.mid",original.fileName)
        val named=store.prepare(editor.project.copy(name="Named"))
        assertEquals("Named.mid",named.fileName)
        val before=store.open(original.token).use{it.readBytes()}
        assertArrayEquals(before,store.open(named.token).use{it.readBytes()})
        val parsed=MidiSystem.getSequence(before.inputStream())
        assertEquals(480,parsed.resolution)
        assertEquals(1,MidiSystem.getMidiFileFormat(before.inputStream()).type)
        val notes=parsed.tracks.flatMap{t->(0 until t.size()).map{t[it]}}
            .filter{(it.message as? ShortMessage)?.command==ShortMessage.NOTE_ON}
        assertEquals(1,notes.size)
        assertEquals(4800L,notes.single().tick)
        val midi=game.papiano.midieditor.midi.MidiCodec.read(before,"Imported")
        assertEquals(1,midi.notes().size)
        val n=midi.notes().single()
        assertEquals(61,n.key);assertEquals(4800L,n.startTick);assertEquals(5040L,n.endTick);assertEquals(100,n.velocity);assertEquals(0,n.channel)
    }
    @Test fun audioWriterFailureCancellationAndColdChooserHaveIndependentPayloads() {
        val dir=temp.newFolder("mp3"); val store=StagedMidiExports(dir)
        val bytes=ByteArray(1152){(it % 254).toByte()}
        val success=store.prepareMp3("Take.mid"){it.writeBytes(bytes)}
        assertEquals("Take.mp3",success.fileName)
        val cold=StagedMidiExports(dir)
        assertArrayEquals(bytes,cold.open(success.token).use{it.readBytes()})
        assertTrue(runCatching{store.prepareMp3("Fail"){it.writeBytes(bytes);error("storage failure")}}.isFailure)
        assertTrue(runCatching{store.prepareMp3("Cancel"){it.writeBytes(bytes);throw java.util.concurrent.CancellationException()}}.isFailure)
        assertTrue(runCatching{store.prepareMp3("Empty"){it.writeBytes(byteArrayOf())}}.isFailure)
        assertEquals(listOf(success.token+".mp3"),dir.list()!!.toList())
        cold.discard(success.token);assertTrue(dir.listFiles()!!.isEmpty())
    }
    @Test fun wavCancellationNeverPublishesPartialAndRepeatedExportWorks() {
        val dir=temp.newFolder("wav")
        val store=StagedMidiExports(dir)
        val fmt=game.papiano.midieditor.audio.AudioExportFormat.WAV
        val older=store.prepare(MidiProject.blank("Keep MIDI"))
        val bytes=java.nio.ByteBuffer.allocate(124).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray());putInt(116);put("WAVEfmt ".toByteArray());putInt(16)
            putShort(1);putShort(2);putInt(48000);putInt(192000);putShort(4);putShort(16)
            put("data".toByteArray());putInt(80)
        }.array()
        assertTrue(runCatching { store.prepareAudio("cancel",fmt){
            it.writeBytes(bytes);throw java.util.concurrent.CancellationException()
        }}.exceptionOrNull() is java.util.concurrent.CancellationException)
        assertTrue(runCatching { store.prepareAudio("bad",fmt){it.writeBytes(ByteArray(44))} }.isFailure)
        assertEquals(listOf(older.token+".mid"),dir.list()!!.toList())
        val wav=store.prepareAudio("Take.wav",fmt){it.writeBytes(bytes)}
        assertEquals("Take.wav",wav.fileName); assertEquals(fmt,wav.audioFormat)
        val cold=StagedMidiExports(dir)
        assertArrayEquals(bytes,cold.open(wav.token).use { it.readBytes() })
        assertTrue(runCatching{cold.open(wav.token,"mp3").close()}.isFailure)
        dir.resolve(wav.token+".wav").appendBytes(byteArrayOf(1))
        assertTrue(runCatching{cold.open(wav.token,"wav").close()}.isFailure)
        cold.discard(wav.token)
        assertTrue(runCatching{cold.open(wav.token).close()}.isFailure)
        assertTrue(cold.open(older.token).use{it.read()>0})
    }
}
