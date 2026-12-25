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

    @Test fun filenameValidation() {
        assertEquals("A_B.mid", ProjectStore.exportFileName("A/B"))
        assertEquals("Demo.MID", ProjectStore.exportFileName("Demo.MID"))
        assertEquals("Project.mid", ProjectStore.exportFileName("..."))
        assertThrows(IllegalArgumentException::class.java) { ProjectStore.normalizeName("   ") }
    }

    @Test fun readLimitAndPathTraversal() {
        assertArrayEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3).inputStream().readBounded(3))
        assertThrows(IllegalArgumentException::class.java) { byteArrayOf(1, 2, 3).inputStream().readBounded(2) }
        val store = ProjectStore(temp.newFolder("secured"))
        assertThrows(IllegalArgumentException::class.java) { store.open("../other") }
    }
}
