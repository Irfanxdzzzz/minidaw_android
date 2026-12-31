package game.papiano.midieditor.audio

import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.auditionView
import java.io.File

enum class AudioExportFormat(val extension:String, val mime:String) {
    MP3("mp3", "audio/mpeg"), WAV("wav", "audio/wav");
}

internal object NativeAudioRender {
    init { System.loadLibrary("minidaw_audio") }
    external fun open(bank:String,target:String,wave:Boolean):Long
    external fun send(handle:Long,status:Int,a:Int,b:Int)
    external fun render(handle:Long,frames:Int):Boolean
    external fun active(handle:Long):Boolean
    external fun finish(handle:Long):Boolean
    external fun close(handle:Long)
}

/** Render an immutable snapshot on a worker. No AudioTrack, microphone, Android codec or network. */
internal object OfflineAudio {
    private const val RATE = 48000L
    private fun frame(us:Long) = (us / 1000_000L)*RATE + ((us % 1000_000L)*RATE+500_000L)/1000_000L

    private const val MAX_WAV_FRAMES = (0xffff_ffffL - 36L) / 4L
    internal fun estimatedBytes(format:AudioExportFormat, frames:Long):Long {
        require(frames>0L) { "Add or import notes before exporting an empty project" }
        return when(format) {
            AudioExportFormat.MP3 -> frames / 2L + 512_000L
            AudioExportFormat.WAV -> {
                // Leave room for the bounded envelope tail. Do not truncate oversized songs.
                require(frames <= MAX_WAV_FRAMES - RATE * 12L) { "Project is too long for a standard WAV (4 GiB limit)" }
                44L + (frames + RATE*12L)*4L
            }
        }
    }
    fun write(format:AudioExportFormat, source:MidiProject, muted:Set<Long>, bank:File, partial:File,
              checkActive:()->Unit, report:(Int)->Unit) {
        checkActive()
        val song = source.auditionView(muted)
        val end = frame(song.microsAtTick(song.durationTicks))
        val needed = estimatedBytes(format,end)
        val available = partial.absoluteFile.parentFile!!.usableSpace
        check(available <= 0 || available >= needed) { "Not enough storage to render this $format" }
        val handle = NativeAudioRender.open(bank.absolutePath, partial.absolutePath, format==AudioExportFormat.WAV)
        check(handle != 0L) { "Cannot open the built-in instrument bank or $format output" }
        try {
            var pos = 0L
            var lastPercent = -1
            fun advance(target:Long) {
                while (pos < target) {
                    checkActive()
                    val n=minOf(target-pos,8192L).toInt()
                    check(NativeAudioRender.render(handle,n)) { "Unable to write $format data. Check free storage." }
                    pos+=n
                    val percentage=(pos*99L/end.coerceAtLeast(1L)).coerceAtMost(99).toInt()
                    if (percentage!=lastPercent) { lastPercent=percentage; report(percentage) }
                }
            }
            var lastTick=-1L
            for ((index,entry) in song.timeline().withIndex()) {
                if(index % 128 == 0)checkActive()
                val m=entry.event.message as? MidiMessage.Channel ?: continue
                val tick=entry.event.tick
                if(tick!=lastTick){ advance(frame(song.microsAtTick(tick))); lastTick=tick }
                NativeAudioRender.send(handle,m.status,m.data1,m.data2)
            }
            advance(end)
            // Release any dangling key or pedal at song end. Preserve actual SF2 decay, bounded for malformed files.
            for(ch in 0..15){
                NativeAudioRender.send(handle,0xb0 or ch,64,0)
                NativeAudioRender.send(handle,0xb0 or ch,123,0)
            }
            val limit=end+RATE*12L
            while(pos<limit && NativeAudioRender.active(handle))advance(minOf(pos+256L,limit))
            checkActive()
            check(NativeAudioRender.finish(handle)) { "$format output could not be finalized" }
            checkActive()
            report(100)
        } finally { NativeAudioRender.close(handle) }
    }
}
