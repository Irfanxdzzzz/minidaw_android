package game.papiano.midieditor

import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiProject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Only a random request ID crosses Activity/process recreation. Never encode the latest autosave
 * in response to a previous chooser. Each file is an immutable, private Type 1 snapshot. */
internal data class ExportRequest(val token: String, val fileName: String)
internal class StagedMidiExports(private val directory: File) {
    private val canonicalId = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    private fun file(token: String): File {
        require(canonicalId.matches(token)) { "Invalid export request" }
        return File(directory, "$token.mid")
    }
    fun prepare(project: MidiProject): ExportRequest {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot open private export storage" }
        prune()
        val id = UUID.randomUUID().toString()
        val target = file(id)
        val partial = File(directory, "$id.part")
        try {
            val bytes = MidiCodec.write(project)
            FileOutputStream(partial).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally { partial.delete() }
        return ExportRequest(id, ProjectStore.exportFileName(project.name))
    }
    /** Open and validate before touching (opening/truncating) the provider's destination. */
    fun open(token: String): FileInputStream {
        val f = file(token)
        check(f.isFile && f.length() >= 14) { "Export request expired or unavailable. Export MIDI again." }
        return f.inputStream()
    }
    fun discard(token: String) { if (canonicalId.matches(token)) file(token).delete() }
    private fun prune() {
        // The OS can remove the task without delivering a cancellation. Only reap our own
        // abandoned request files, never a project, URI, or a concurrently active recent chooser.
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        directory.listFiles()?.forEach { f ->
            if (f.isFile && f.extension in setOf("mid","part") && canonicalId.matches(f.nameWithoutExtension)
                && f.lastModified() < cutoff) f.delete()
        }
    }
}
