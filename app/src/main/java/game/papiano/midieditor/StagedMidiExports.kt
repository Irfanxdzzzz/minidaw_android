package game.papiano.midieditor

import game.papiano.midieditor.audio.AudioExportFormat
import game.papiano.midieditor.midi.MidiCodec
import game.papiano.midieditor.midi.MidiProject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Only a random request ID crosses Activity/process recreation. Never encode the latest autosave
 * in response to a previous chooser. Each file is an immutable, private snapshot of its confirmed format. */
internal data class ExportRequest(val token: String, val fileName: String, val audioFormat:AudioExportFormat?=null)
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
    fun prepareMp3(name:String,render:(File)->Unit) = prepareAudio(name, AudioExportFormat.MP3, render)
    fun prepareAudio(name:String,format:AudioExportFormat,render:(File)->Unit): ExportRequest {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot open private export storage" }
        prune()
        val id=UUID.randomUUID().toString()
        val partial=file(id,"part")
        try {
            render(partial)
            check(partial.isFile && partial.length() >= (if(format==AudioExportFormat.WAV)48L else 576L)) { "Renderer produced no $format audio" }
            if(format==AudioExportFormat.WAV) validateWav(partial)
            Files.move(partial.toPath(),file(id,format.extension).toPath(),StandardCopyOption.ATOMIC_MOVE)
        } finally { partial.delete() }
        val base=ProjectStore.exportFileName(name).replace(Regex("(?i)\\.midi?$"),"")
        return ExportRequest(id,if(base.endsWith("."+format.extension,true))base else "$base.${format.extension}",format)
    }
    /** Open and validate before touching (opening/truncating) the provider's destination. */
    private fun validateWav(f:File) {
        val h=ByteArray(44)
        java.io.DataInputStream(f.inputStream()).use { it.readFully(h) }
        val b=java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        fun u32(offset:Int)=b.getInt(offset).toLong() and 0xffff_ffffL
        fun tag(offset:Int,value:String)=String(h,offset,4,Charsets.US_ASCII)==value
        val size=u32(40)
        check(tag(0,"RIFF") && tag(8,"WAVE") && tag(12,"fmt ") && tag(36,"data") &&
            u32(16)==16L && b.getShort(20).toInt()==1 && b.getShort(22).toInt()==2 &&
            u32(24)==48000L && u32(28)==192000L && b.getShort(32).toInt()==4 && b.getShort(34).toInt()==16 &&
            size>0L && size%4L==0L && 44L+size==f.length() && u32(4)==36L+size) { "Incomplete WAV export" }
    }
    fun open(token: String, extension:String?=null): FileInputStream {
        val formats=listOf("mid","mp3","wav")
        val allowed=if(extension==null)formats else listOf(extension).filter { it in formats }
        val f = allowed.asSequence().map { file(token,it) }.firstOrNull { it.isFile }
        check(f != null && f.length() >= 14) { "Export request expired or unavailable. Export again." }
        if(f.extension=="wav") validateWav(f)
        return f.inputStream()
    }
    fun discard(token: String) { if (canonicalId.matches(token)) { file(token).delete(); file(token,"mp3").delete(); file(token,"wav").delete() } }
    private fun prune() {
        // The OS can remove the task without delivering a cancellation. Only reap our own
        // abandoned request files, never a project, URI, or a concurrently active recent chooser.
        val cutoff = System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000
        directory.listFiles()?.forEach { f ->
            if (f.isFile && f.extension in setOf("mid","mp3","wav","part") && canonicalId.matches(f.nameWithoutExtension)
                && f.lastModified() < cutoff) f.delete()
        }
    }
}
