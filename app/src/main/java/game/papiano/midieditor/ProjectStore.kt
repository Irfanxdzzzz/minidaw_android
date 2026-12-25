package game.papiano.midieditor

import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiProject
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

data class ProjectInfo(val id: String, val name: String, val modified: Long)
data class OpenProject(val id: String, val project: MidiProject)

internal const val MAX_MIDI_BYTES = 32 * 1024 * 1024

internal fun InputStream.readBounded(limit: Int): ByteArray {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        if (count == 0) continue
        require(result.size() <= limit - count) { "File is larger than the supported limit" }
        result.write(buffer, 0, count)
    }
    return result.toByteArray()
}

/** Private local file: metadata + canonical SMF Type 1, committed with atomic replacement. */
class ProjectStore(private val directory: File) {
    init { check(directory.mkdirs() || directory.isDirectory) }
    private fun file(id: String): File {
        require(UUID.fromString(id).toString() == id) { "Invalid project ID" }
        return File(directory, "$id.mdw")
    }

    @Synchronized
    fun create(project: MidiProject): OpenProject {
        val opened = OpenProject(UUID.randomUUID().toString(), project)
        save(opened)
        return opened
    }

    @Synchronized
    fun save(opened: OpenProject) {
        val normalized = normalizeName(opened.project.name)
        val bytes = MidiCodec.write(opened.project) // project display name is stored in the wrapper, not the SMF
        require(bytes.size <= MAX_MIDI_BYTES) { "Project exceeds the file limit" }
        val target = file(opened.id)
        val temp = File.createTempFile("save-", ".tmp", directory)
        try {
            FileOutputStream(temp).use { output ->
                val data = DataOutputStream(BufferedOutputStream(output))
                data.writeInt(MAGIC)
                data.writeUTF(normalized)
                data.writeInt(bytes.size)
                data.write(bytes)
                data.flush()
                output.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    @Synchronized
    fun open(id: String): OpenProject = DataInputStream(BufferedInputStream(file(id).inputStream())).use {
        val name = readName(it)
        val size = it.readInt()
        require(size in 14..MAX_MIDI_BYTES) { "Invalid project data size" }
        val bytes = ByteArray(size)
        it.readFully(bytes)
        require(it.read() == -1) { "Invalid project data" }
        OpenProject(id, MidiCodec.read(bytes, name))
    }

    @Synchronized
    fun list(): List<ProjectInfo> = directory.listFiles { f -> f.isFile && f.extension == "mdw" }
        .orEmpty().mapNotNull { f ->
            runCatching {
                val id = f.nameWithoutExtension
                file(id)
                DataInputStream(BufferedInputStream(f.inputStream())).use {
                    ProjectInfo(id, readName(it), f.lastModified())
                }
            }.getOrNull()
        }.sortedByDescending { it.modified }

    @Synchronized
    fun rename(id: String, newName: String) {
        val normalized = normalizeName(newName)
        val target = file(id)
        val temp = File.createTempFile("rename-", ".tmp", directory)
        try {
            DataInputStream(BufferedInputStream(target.inputStream())).use { input ->
                val previous = readName(input)
                val size = input.readInt()
                require(size in 14..MAX_MIDI_BYTES) { "Invalid project data size" }
                if (previous == normalized) return
                FileOutputStream(temp).use { raw ->
                    val output = DataOutputStream(BufferedOutputStream(raw))
                    output.writeInt(MAGIC)
                    output.writeUTF(normalized)
                    output.writeInt(size)
                    // Only the wrapper changed. Preserve every original embedded SMF byte.
                    val buffer = ByteArray(16 * 1024)
                    var remaining = size
                    while (remaining > 0) {
                        val n = minOf(buffer.size, remaining)
                        input.readFully(buffer, 0, n)
                        output.write(buffer, 0, n)
                        remaining -= n
                    }
                    require(input.read() == -1) { "Invalid project data" }
                    output.flush()
                    raw.fd.sync()
                }
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    @Synchronized
    fun delete(id: String) {
        check(file(id).delete()) { "Could not delete project" }
    }

    private fun readName(input: DataInputStream): String {
        require(input.readInt() == MAGIC) { "Not a MiniDAW project" }
        return normalizeName(input.readUTF())
    }

    companion object {
        private const val MAGIC = 0x4d445731 // MDW1
        fun normalizeName(value: String): String = value.trim()
            .replace(Regex("[\\p{Cntrl}]"), "").trim().take(80)
            .also { require(it.isNotBlank()) { "Enter a project name" } }

        fun exportFileName(name: String): String {
            val base = normalizeName(name).replace(Regex("[\\\\/:*?\"<>|]"), "_")
                .trim().trimEnd('.').ifBlank { "Project" }
            return if (base.endsWith(".mid", ignoreCase = true)) base else "$base.mid"
        }
    }
}
