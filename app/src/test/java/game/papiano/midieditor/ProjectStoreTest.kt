package game.papiano.midieditor

import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiProject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProjectStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun createRenameReopenDelete() {
        val folder = temp.newFolder("projects")
        val first = ProjectStore(folder)
        val entry = first.create(MidiProject.blank("My song"))
        assertEquals(listOf("My song"), first.list().map { it.name })
        val second = ProjectStore(folder)
        assertEquals("My song", second.open(entry.id).project.name)
        second.rename(entry.id, "  New name  ")
        val project = second.open(entry.id).project
        assertEquals("New name", project.name)
        assertEquals(1, project.tracks.size)
        val data = MidiCodec.write(project)
        assertEquals(0, data[8].toInt())
        assertEquals(1, data[9].toInt())
        second.delete(entry.id)
        assertTrue(second.list().isEmpty())
    }

    @Test fun renamePreservesExactEmbeddedMidiAndFailedRenameKeepsOriginal() {
        val folder = temp.newFolder("rename-payload")
        val store = ProjectStore(folder)
        val opened = store.create(MidiProject.blank("Before"))
        val file = java.io.File(folder, "${opened.id}.mdw")
        fun payload(): ByteArray = java.io.DataInputStream(file.inputStream()).use { input ->
            input.readInt(); input.readUTF()
            ByteArray(input.readInt()).also { input.readFully(it) }
        }
        val before = payload()
        store.rename(opened.id, "After")
        assertArrayEquals(before, payload())
        assertEquals("After", store.open(opened.id).project.name)
        assertThrows(IllegalArgumentException::class.java) { store.rename(opened.id, "  ") }
        assertArrayEquals(before, payload())
    }

    @Test fun filenameValidation() {
        assertEquals("A_B.mid", ProjectStore.exportFileName("A/B"))
        assertEquals("Demo.MID", ProjectStore.exportFileName("Demo.MID"))
        assertEquals("Project.mid", ProjectStore.exportFileName("..."))
        assertEquals("Untitled.mid", ProjectStore.exportFileName("Untitled"))
        assertEquals("Project.mid", ProjectStore.exportFileName(""))
        assertEquals("Project.mid", ProjectStore.exportFileName(".mid"))
        assertEquals("Hidden.mid", ProjectStore.exportFileName(".Hidden.mid"))
        assertEquals("My song.midi", ProjectStore.exportFileName("My song.midi"))
        assertTrue(MidiExportDestination.hasMidiExtension("Untitled.mid"))
        assertTrue(MidiExportDestination.hasMidiExtension("Named.MIDI"))
        assertFalse(MidiExportDestination.hasMidiExtension(".mid"))
        assertFalse(MidiExportDestination.hasMidiExtension("Named.mid.rtx"))
        assertFalse(MidiExportDestination.hasMidiExtension("Untitled"))
        assertTrue(MidiExportDestination.compatibleMime("audio/midi"))
        assertTrue(MidiExportDestination.compatibleMime("application/octet-stream"))
        assertFalse(MidiExportDestination.compatibleMime("text/plain"))
        val token="12345678-abcd-4321-9876-123456789abc"
        assertEquals("Untitled-$token.mid",MidiExportDestination.correctedName("Untitled",token))
        assertEquals("Song-$token.mid",MidiExportDestination.correctedName("Song.mid.rtx",token))
        assertTrue(MidiExportDestination.correctedName("音".repeat(80),token).toByteArray(Charsets.UTF_8).size<255)

        assertThrows(IllegalArgumentException::class.java) { ProjectStore.normalizeName("   ") }
    }

    @Test fun providerCorrectionOnlyUsesReturnedUriAndPreservesValidNames() {
        val token="12345678-abcd-4321-9876-123456789abc"
        val queries=mutableListOf<String>()
        val renamed=mutableListOf<Pair<String,String>>()
        val model=MidiExportDestination
        val result=model.verifyWrittenDocument("first",token,
            displayName={u->queries.add(u);if(u=="first")"Untitled.mid.rtx" else "Untitled-$token.mid"},
            documentType={u->assertEquals("new",u);"audio/midi"},
            rename={u,title->renamed.add(u to title);"new"})
        assertEquals("MIDI exported as Untitled-$token.mid",result)
        assertEquals(listOf("first","new"),queries)
        assertEquals(listOf("first" to "Untitled-$token.mid"),renamed)
        assertEquals("MIDI exported",model.verifyWrittenDocument("first",token,
            displayName={"Untitled.MID"},documentType={"audio/midi"},rename={_,_->error("Must not rename valid title")}))
        assertTrue(model.verifyWrittenDocument("first",token,
            displayName={"Untitled"},documentType={null},rename={_,_->null}).contains("could not be confirmed as .mid"))
        assertTrue(model.verifyWrittenDocument("first",token,
            displayName={"Untitled.mid"},documentType={"text/plain"},rename={_,_->error("No speculative rename")}).contains("text/plain"))
        assertTrue(model.verifyWrittenDocument("first",token,
            displayName={"Untitled"},documentType={null},rename={_,_->throw SecurityException()}).contains("could not be confirmed as .mid"))
    }

    @Test fun readLimitAndPathTraversal() {
        assertArrayEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3).inputStream().readBounded(3))
        assertThrows(IllegalArgumentException::class.java) { byteArrayOf(1, 2, 3).inputStream().readBounded(2) }
        val store = ProjectStore(temp.newFolder("secured"))
        assertThrows(IllegalArgumentException::class.java) { store.open("../other") }
    }
}
