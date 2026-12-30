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
    private fun file(token: String, suffix:String="mid"): File {
        require(canonicalId.matches(token)) { "Invalid export request" }
        return File(directory, "$token.$suffix")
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
    fun prepareMp3(name:String,render:(File)->Unit): ExportRequest {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot open private export storage" }
        prune()
        val id=UUID.randomUUID().toString()
        val partial=file(id,"part")
        try {
            render(partial)
            check(partial.isFile && partial.length()>=576) { "Encoder produced no MP3 audio" }
            Files.move(partial.toPath(),file(id,"mp3").toPath(),StandardCopyOption.ATOMIC_MOVE)
        } finally { partial.delete() }
        val base=ProjectStore.exportFileName(name).dropLast(4)
        return ExportRequest(id,if(base.endsWith(".mp3",true))base else "$base.mp3")
    }
    /** Open and validate before touching (opening/truncating) the provider's destination. */
    fun open(token: String): FileInputStream {
        val f = file(token).takeIf { it.exists() } ?: file(token,"mp3")
        check(f.isFile && f.length() >= 14) { "Export request expired or unavailable. Export again." }
        return f.inputStream()
    }
    fun discard(token: String) { if (canonicalId.matches(token)) { file(token).delete(); file(token,"mp3").delete() } }
    private fun prune() {
        // The OS can remove the task without delivering a cancellation. Only reap our own
        // abandoned request files, never a project, URI, or a concurrently active recent chooser.
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        directory.listFiles()?.forEach { f ->
            if (f.isFile && f.extension in setOf("mid","mp3","part") && canonicalId.matches(f.nameWithoutExtension)
                && f.lastModified() < cutoff) f.delete()
        }
    }
}
