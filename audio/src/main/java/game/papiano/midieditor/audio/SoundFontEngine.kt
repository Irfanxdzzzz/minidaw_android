package game.papiano.midieditor.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal object NativeAudio {
    init { System.loadLibrary("minidaw_audio") }
    external fun create(path: String, sampleRate: Int): Long
    external fun destroy(handle: Long)
    external fun startDevice(handle: Long): Boolean
    external fun stopDevice(handle: Long)
    external fun serviceDevice(handle: Long): Boolean
    external fun resetStopped(handle: Long)
    external fun renderPcm(handle: Long, out: ShortArray, frames: Int)
    external fun send(handle: Long, status: Int, data1: Int, data2: Int): Boolean
    external fun sendBatch(handle:Long,packed:IntArray,from:Int,count:Int):Boolean
    external fun hasPreset(handle: Long, bank: Int, program: Int): Boolean
    external fun presetCount(handle: Long): Int
}

/**
 * One real SF2 sample bank with independent channels, plus an internal drum click channel.
 * Native AAudio output is preferred; AudioTrack is the compatibility fallback.
 * Audio export uses a separate offline instance of this same bank. Keep sound I/O off the UI thread.
 */
class SoundFontEngine(context: Context) : Closeable {
    private val app = context.applicationContext
    private val lock = Any()
    private val generation = AtomicLong()
    // Audio service lookup belongs with native bank/device initialization on the audio worker;
    // creating the Android ViewModel must not make a synchronous audio service call.
    private val sampleRate: Int by lazy {
        AudioTrack.getNativeOutputSampleRate(AudioManager.STREAM_MUSIC)
            .takeIf { it in 8000..192000 } ?: 48000
    }
    private var handle = 0L
    private var closed = false
    @Volatile private var output: AudioOutput? = null
    @Volatile var soundFontName: String? = null
        private set
    @Volatile var lastError: String? = null
        private set
    val isReady: Boolean get() = output?.running == true
    val presetCount: Int get() = synchronized(lock) {
        if (handle != 0L) NativeAudio.presetCount(handle) else 0
    }

    /** Load the privately bundled actual GM bank, not an oscillator. */
    fun loadDefaultSoundFont(): Boolean {
        return try {
            val font = bundledBankFile()
            loadSoundFont(font.absolutePath, "General MIDI")
        } catch (e: Exception) {
            lastError = e.message ?: "Unable to read the included SoundFont."
            false
        }
    }

    private fun bundledBankFile():File = synchronized(bankInstallLock) {
        val dir=File(app.cacheDir,"minidaw-fonts")
        check(dir.isDirectory || dir.mkdirs()) { "Cannot open instrument storage" }
        val bank=File(dir,"TimGM6mb.sf2")
        if(!bank.isFile || bank.length()!=5969788L) {
            val partial=File.createTempFile("gm-", ".tmp", dir)
            try {
                app.assets.open("soundfonts/TimGM6mb.sf2").use { input ->
                    partial.outputStream().use { output -> input.copyTo(output) }
                }
                check(partial.length()==5969788L) { "Incomplete built-in instrument bank" }
                java.nio.file.Files.move(partial.toPath(),bank.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally { partial.delete() }
        }
        bank
    }

    fun renderMp3(project:game.papiano.midieditor.midi.MidiProject, muted:Set<Long>, target:File,
                  checkActive:()->Unit, report:(Int)->Unit) {
        renderAudio(AudioExportFormat.MP3,project,muted,target,checkActive,report)
    }

    fun renderAudio(format:AudioExportFormat, project:game.papiano.midieditor.midi.MidiProject,
                    muted:Set<Long>, target:File, checkActive:()->Unit, report:(Int)->Unit) {
        try { OfflineAudio.write(format,project,muted,bundledBankFile(),target,checkActive,report) }
        catch(e:LinkageError){ throw IllegalStateException("$format renderer unavailable on this device",e) }
    }

    /**
     * Install the privately bundled bank from its extracted asset. Keep the
     * current native handle on failure, and preserve its running/stopped state.
     * No caller can supply an arbitrary external SF2 path.
     */
    private fun loadSoundFont(path: String, displayName:String): Boolean {
        val ticket = generation.incrementAndGet()
        val file = File(path)
        if (!file.isFile || file.length() !in 1L..MAX_FONT_BYTES) {
            lastError = "The included instrument bank is unavailable."
            return false
        }
        val next = try {
            NativeAudio.create(file.absolutePath, sampleRate)
        } catch (e: LinkageError) {
            lastError = "Native audio library unavailable: ${e.message.orEmpty()}"
            return false
        }
        if (next == 0L) {
            lastError = "The included instrument bank could not be loaded."
            return false
        }
        synchronized(lock) {
            if (closed || ticket != generation.get()) {
                NativeAudio.destroy(next)
                return false
            }
            val previous = handle
            val previousName = soundFontName
            val restart = output?.running == true
            stopLocked()
            handle = next
            soundFontName = displayName
            if (restart && !startLocked()) {
                NativeAudio.destroy(next)
                handle = previous
                soundFontName = previousName
                if (previous != 0L) startLocked()
                lastError = "Unable to start audio with the included bank."
                return false
            }
            if (previous != 0L) NativeAudio.destroy(previous)
            lastError = null
            return true
        }
    }

    fun start(): Boolean = synchronized(lock) {
        if (closed) return@synchronized false
        startLocked()
    }

    private fun startLocked(): Boolean {
        if (output?.running == true) return true
        stopLocked()
        if (handle == 0L) {
            lastError = "The included instrument bank is unavailable."
            return false
        }
        val newOutput = AudioOutput(handle, sampleRate)
        if (!newOutput.start()) {
            lastError = "Unable to open Android audio output."
            return false
        }
        output = newOutput
        lastError = null
        return true
    }

    fun stop() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        val old = output
        output = null
        old?.shutdown()
        if (handle != 0L) NativeAudio.resetStopped(handle)
    }

    override fun close() = synchronized(lock) {
        if (!closed) {
            generation.incrementAndGet()
            closed = true
            stopLocked()
            if (handle != 0L) NativeAudio.destroy(handle)
            handle = 0L
            soundFontName = null
        }
    }

    fun hasPreset(bank: Int, program: Int): Boolean = synchronized(lock) {
        handle != 0L && bank in 0..16383 && program in 0..127 &&
            NativeAudio.hasPreset(handle, bank, program)
    }

    fun send(status: Int, data1: Int, data2: Int = 0): Boolean = synchronized(lock) {
        sendLocked(status, data1, data2)
    }

    /** Transport's same-deadline MIDI batch: one lock and JNI crossing, ordered native enqueue. */
    internal fun sendBatch(packed:IntArray,from:Int,count:Int):Boolean=synchronized(lock){
        handle!=0L && output?.running==true && from>=0 && count>=0 &&
            from<=packed.size-count && NativeAudio.sendBatch(handle,packed,from,count)
    }

    private fun sendLocked(status: Int, data1: Int, data2: Int): Boolean {
        if (handle == 0L || output?.running != true || status !in 0x80..0xEF ||
            data1 !in 0..127 || data2 !in 0..127) return false
        return NativeAudio.send(handle, status, data1, data2)
    }

    fun noteOn(channel: Int, note: Int, velocity: Int): Boolean =
        channel in 0..15 && send(0x90 or channel, note, velocity)
    fun noteOff(channel: Int, note: Int): Boolean =
        channel in 0..15 && send(0x80 or channel, note)
    fun controlChange(channel: Int, controller: Int, value: Int): Boolean =
        channel in 0..15 && send(0xB0 or channel, controller, value)
    fun programChange(channel: Int, program: Int): Boolean =
        channel in 0..15 && send(0xC0 or channel, program)
    fun setInstrument(channel: Int, bank: Int, program: Int): Boolean = synchronized(lock) {
        if (channel !in 0..15 || bank !in 0..16383 || program !in 0..127) return@synchronized false
        sendLocked(0xB0 or channel, 0, bank shr 7) &&
            sendLocked(0xB0 or channel, 32, bank and 127) &&
            sendLocked(0xC0 or channel, program, 0)
    }
    /** Cancel all sounding notes and pedals while preserving selected instruments. */
    fun allNotesOff(): Boolean = special(0x102,0)
    /** Reset previous song's controller/program state before applying seek or new project events. */
    internal fun resetChannels(): Boolean = special(0x100,0)
    internal fun click(accent: Boolean): Boolean = special(0x101,if(accent) 1 else 0)

    private fun special(status: Int, data: Int): Boolean = synchronized(lock) {
        handle != 0L && output?.running == true && NativeAudio.send(handle,status,data,0)
    }

    private class AudioOutput(private val handle: Long, private val sampleRate: Int) {
        @Volatile var running: Boolean = false
            private set
        @Volatile private var track: AudioTrack? = null
        private var thread: Thread? = null
        private var useNative = false

        fun start(): Boolean {
            useNative = NativeAudio.startDevice(handle)
            if (!useNative) {
                NativeAudio.stopDevice(handle)
                track = openTrack() ?: return false
            }
            running = true
            try {
                thread = Thread(::pump, "MiniDAW-audio").apply { start() }
            } catch (_: Exception) {
                running = false
                NativeAudio.stopDevice(handle)
                releaseTrack(track)
                track = null
                return false
            }
            return true
        }

        private fun openTrack(): AudioTrack? {
            val minBytes = AudioTrack.getMinBufferSize(sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBytes <= 0) return null
            var candidate: AudioTrack? = null
            return try {
                candidate = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(minBytes, 2048))
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()
                if (candidate.state != AudioTrack.STATE_INITIALIZED) {
                    candidate.release()
                    null
                } else {
                    candidate.play()
                    candidate
                }
            } catch (_: Exception) {
                releaseTrack(candidate)
                null
            }
        }

        private fun pump() {
            try {
                if (useNative) {
                    // The original Papiano output core services device route changes off callback.
                    // The device implementation samples hardware timestamps every 20ms.
                    // This control pump does not render PCM and should not compete at audio priority.
                    while (running && NativeAudio.serviceDevice(handle)) Thread.sleep(20)
                    NativeAudio.stopDevice(handle)
                    if (running) {
                        track = openTrack()
                        if (track == null) return
                    }
                }
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                val pcm = ShortArray(512)
                while (running) {
                    val current = track ?: break
                    NativeAudio.renderPcm(handle, pcm, pcm.size / 2)
                    var offset = 0
                    while (running && offset < pcm.size) {
                        val count = current.write(pcm, offset, pcm.size-offset, AudioTrack.WRITE_BLOCKING)
                        if (count < 0) return
                        if (count == 0) Thread.sleep(1) else offset += count
                    }
                }
            } catch (_: InterruptedException) {
                // Normal shutdown.
            } catch (_: Exception) {
                // Failure is surfaced by running/isReady.
            } finally {
                running = false
                NativeAudio.stopDevice(handle)
                releaseTrack(track)
                track = null
            }
        }

        fun shutdown() {
            running = false
            try { track?.pause() } catch (_: IllegalStateException) {}
            thread?.interrupt()
            // Never free the native engine until its render owner has exited.
            val worker = thread
            if (worker != null && worker !== Thread.currentThread()) {
                var interrupted = false
                while (worker.isAlive) {
                    try { worker.join() } catch (_: InterruptedException) { interrupted = true }
                }
                if (interrupted) Thread.currentThread().interrupt()
            }
            thread = null
        }

        private fun releaseTrack(t: AudioTrack?) {
            if (t == null) return
            try { t.pause() } catch (_: IllegalStateException) {}
            try { t.flush() } catch (_: IllegalStateException) {}
            try { t.release() } catch (_: IllegalStateException) {}
        }
    }

    companion object { private val bankInstallLock = Any(); const val MAX_FONT_BYTES: Long = 128L * 1024L * 1024L }
}
