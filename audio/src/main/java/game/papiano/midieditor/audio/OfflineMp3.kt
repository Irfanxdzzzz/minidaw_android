package game.papiano.midieditor.audio

import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.auditionView
import java.io.File

internal object NativeMp3 {
    init { System.loadLibrary("minidaw_audio") }
    external fun open(bank:String,target:String):Long
    external fun send(handle:Long,status:Int,a:Int,b:Int)
    external fun render(handle:Long,frames:Int):Boolean
    external fun active(handle:Long):Boolean
    external fun finish(handle:Long):Boolean
    external fun close(handle:Long)
}

/** Render an immutable snapshot on a worker. No AudioTrack, microphone, Android codec or network. */
internal object OfflineMp3 {
    private const val RATE = 48000L
    private fun frame(us:Long) = (us / 1000_000L)*RATE + ((us % 1000_000L)*RATE+500_000L)/1000_000L

    fun write(source:MidiProject, muted:Set<Long>, bank:File, partial:File,
              checkActive:()->Unit, report:(Int)->Unit) {
        checkActive()
        val song = source.auditionView(muted)
        val end = frame(song.microsAtTick(song.durationTicks))
        require(end>0L) { "Add or import notes before exporting an empty project" }
        val needed = end / 2 + 512_000L // 192kbps = 0.5 bytes per stereo sample frame; reserve room for release.
        val available = partial.absoluteFile.parentFile!!.usableSpace
        check(available <= 0 || available >= needed) { "Not enough storage to render this MP3" }
        val handle = NativeMp3.open(bank.absolutePath, partial.absolutePath)
        check(handle != 0L) { "Cannot open the built-in instrument bank or MP3 output" }
        try {
            var pos = 0L
            var lastPercent = -1
            fun advance(target:Long) {
                while (pos < target) {
                    checkActive()
                    val n=minOf(target-pos,8192L).toInt()
                    check(NativeMp3.render(handle,n)) { "Unable to write MP3 data. Check free storage." }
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
                NativeMp3.send(handle,m.status,m.data1,m.data2)
            }
            advance(end)
            // Release any dangling key or pedal at song end. Preserve actual SF2 decay, bounded for malformed files.
            for(ch in 0..15){
                NativeMp3.send(handle,0xb0 or ch,64,0)
                NativeMp3.send(handle,0xb0 or ch,123,0)
            }
            val limit=end+RATE*12L
            while(pos<limit && NativeMp3.active(handle))advance(minOf(pos+256L,limit))
            checkActive()
            check(NativeMp3.finish(handle)) { "MP3 encoder could not finish writing" }
            checkActive()
            report(100)
        } finally { NativeMp3.close(handle) }
    }
}
