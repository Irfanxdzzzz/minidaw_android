package game.papiano.midieditor.audio

import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiProject
import java.io.Closeable
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Pure time map for host-side tests. Uses the project's tick/tempo conversion, not fixed BPM. */
internal data class TimedMidiMessage(val tick: Long, val microseconds: Long, val message: MidiMessage.Channel)
internal class PlaybackPlan(val project: MidiProject, minimumEndTick: Long = 0L) {
    val endTick = maxOf(project.durationTicks, minimumEndTick)
    val endUs = project.microsAtTick(endTick)
    val events = project.timeline().mapNotNull { entry ->
        val m = entry.event.message as? MidiMessage.Channel ?: return@mapNotNull null
        TimedMidiMessage(entry.event.tick, project.microsAtTick(entry.event.tick), m)
    }
    fun firstAtOrAfter(tick: Long): Int {
        var low=0
        var high=events.size
        while(low<high) {
            val mid=low+(high-low)/2
            if(events[mid].tick<tick) low=mid+1 else high=mid
        }
        return low
    }
    private data class Meter(val tick: Long,val numerator: Int,val denominator: Long)
    private val meters = buildList {
        add(Meter(0,4,4))
        for(e in project.timeSignatureEvents()) {
            val denominator=e.denominator ?: continue
            if(denominator !in 1L..32L || e.numerator<=0) continue
            if(last().tick==e.tick) removeAt(lastIndex)
            add(Meter(e.tick,e.numerator,denominator))
        }
    }
    /** Tick of the next beat (including fromTick if aligned) & bar-accent flag. */
    fun nextBeat(fromTick: Long): Pair<Long,Boolean> {
        val index=meters.indexOfLast { it.tick<=fromTick }.coerceAtLeast(0)
        val next=meters[index]
        val length=(project.ppq.toLong()*4/next.denominator).coerceAtLeast(1L)
        val delta=fromTick-next.tick
        val beat=delta/length + (if(delta%length==0L) 0 else 1)
        val result = if(beat>(Long.MAX_VALUE-next.tick)/length) Long.MAX_VALUE
            else next.tick+beat*length
        if(index+1<meters.size && meters[index+1].tick<=result) {
            return meters[index+1].tick to true
        }
        return result to (beat%next.numerator.toLong()==0L)
    }
}

/**
 * Realtime MIDI transport. Playback runs on a monotonic clock independent of UI refresh.
 * Tick-to-time is computed by the source project tempo map (including tempo changes).
 * Events at identical times preserve file ordering. The native callback consumes messages
 * in FIFO order on the next audio block; this is realtime preview, not offline export.
 */
internal interface PlaybackOutput {
    val isReady: Boolean
    fun send(status: Int, data1: Int, data2: Int): Boolean
    fun resetChannels(): Boolean
    fun allNotesOff(): Boolean
    fun click(accent: Boolean): Boolean
}
class MidiTransport internal constructor(private val engine: PlaybackOutput) : Closeable {
    constructor(engine: SoundFontEngine) : this(object : PlaybackOutput {
        override val isReady get() = engine.isReady
        override fun send(status: Int, data1: Int, data2: Int) = engine.send(status,data1,data2)
        override fun resetChannels() = engine.resetChannels()
        override fun allNotesOff() = engine.allNotesOff()
        override fun click(accent: Boolean) = engine.click(accent)
    })
    private val lock=Any()
    private val scheduler=ScheduledThreadPoolExecutor(1) { r ->
        Thread(r,"MiniDAW-transport").apply { isDaemon=true }
    }.apply { removeOnCancelPolicy=true }
    private var future: ScheduledFuture<*>?=null
    private var plan: PlaybackPlan?=null
    private var startNs=0L
    private var startUs=0L
    private var cursor=0
    private var stoppedTick=0L
    private var clickTick=0L
    private var clickAccent=true
    private var metronome=false
    private var closed=false
    @Volatile var isPlaying: Boolean=false
        private set
    @Volatile var lastError: String?=null
        private set
    val positionTick: Long get()=synchronized(lock) { positionLocked() }

    private fun currentUs(): Long {
        val elapsed=((System.nanoTime()-startNs).coerceAtLeast(0L))/1000L
        return if(elapsed>Long.MAX_VALUE-startUs) Long.MAX_VALUE else startUs+elapsed
    }
    private fun positionLocked(): Long {
        val p=plan ?: return stoppedTick
        return if(isPlaying) p.project.tickAtMicros(currentUs()).coerceAtMost(p.endTick)
            else stoppedTick
    }

    /** minimumEndTick permits recording against a backing track beyond its existing last note. */
    fun play(project: MidiProject,tick: Long=0L,minimumEndTick: Long=0L): Boolean = synchronized(lock) {
        if(closed || tick<0L || minimumEndTick<0L) return@synchronized false
        val p=PlaybackPlan(project,maxOf(tick,minimumEndTick))
        beginLocked(p,tick)
    }

    private fun beginLocked(p: PlaybackPlan,tick: Long): Boolean {
        cancelLocked()
        plan=p
        stoppedTick=tick
        if(!engine.isReady) {
            lastError="Audio output is not ready."
            return false
        }
        // Restore setup and pedal-held active notes before first scheduled tick.
        if(!engine.resetChannels()) {
            lastError="Could not reset MIDI playback."
            return false
        }
        val seekMessages=p.project.seekMessages(tick)
        if(seekMessages.size>=15000) {
            engine.allNotesOff()
            lastError="Too many preceding controller events for reliable seek."
            return false
        }
        for(m in seekMessages) {
            if(!engine.send(m.status,m.data1,m.data2)) {
                engine.allNotesOff()
                lastError="MIDI playback setup overflowed."
                return false
            }
        }
        startUs=p.project.microsAtTick(tick)
        startNs=System.nanoTime()
        cursor=p.firstAtOrAfter(tick)
        val beat=p.nextBeat(tick)
        clickTick=beat.first
        clickAccent=beat.second
        lastError=null
        isPlaying=true
        // Zero-time events must enter the queue immediately, not wait for a UI refresh.
        pumpLocked()
        if(isPlaying) future=scheduler.scheduleWithFixedDelay({
            synchronized(lock) { if(isPlaying) pumpLocked() }
        },2,2,TimeUnit.MILLISECONDS)
        return lastError==null
    }

    private fun pumpLocked() {
        val p=plan ?: return
        if(!engine.isReady) {
            stoppedTick=positionLocked()
            lastError="Audio output disconnected."
            cancelLocked()
            return
        }
        val now=currentUs()
        val limit=minOf(now,p.endUs)
        while(cursor<p.events.size && p.events[cursor].microseconds<=limit) {
            val m=p.events[cursor++].message
            if(!engine.send(m.status,m.data1,m.data2)) {
                stoppedTick=positionLocked()
                lastError="MIDI playback queue overflowed."
                engine.allNotesOff()
                cancelLocked()
                return
            }
        }
        if(metronome && clickTick<=p.endTick && p.project.microsAtTick(clickTick)<=limit) {
            // A stalled thread should not replay a burst of old clicks. At most one click per pump.
            var accent=clickAccent
            val current=p.project.tickAtMicros(limit).coerceAtMost(p.endTick)
            if(clickTick<Long.MAX_VALUE) {
                var next=p.nextBeat(clickTick+1)
                if(next.first<=current && next.first<Long.MAX_VALUE) {
                    val around=p.nextBeat(current)
                    next=if(around.first==current) p.nextBeat(current+1) else around
                    accent=around.first==current && around.second
                }
                clickTick=next.first
                clickAccent=next.second
            }
            engine.click(accent)
        } else if(!metronome) {
            // Keep the beat cursor aligned when enabling the metronome mid-playback.
            val current=p.project.tickAtMicros(limit)
            if(current<Long.MAX_VALUE) {
                val beat=p.nextBeat(current+1)
                clickTick=beat.first
                clickAccent=beat.second
            }
        }
        if(now>=p.endUs) {
            stoppedTick=p.endTick
            engine.allNotesOff()
            cancelLocked()
        }
    }
    private fun cancelLocked() {
        isPlaying=false
        future?.cancel(false)
        future=null
    }

    /** Pause keeps the cursor but cancels sounding notes and pedals. */
    fun pause()=synchronized(lock) {
        if(isPlaying) stoppedTick=positionLocked()
        cancelLocked()
        engine.allNotesOff()
        Unit
    }

    /** Seek does not guess note structure. A playing transport restores real MIDI channel state. */
    fun seek(tick: Long): Boolean=synchronized(lock) {
        if(closed || tick<0L) return@synchronized false
        val p=plan
        if(isPlaying && p!=null) beginLocked(
            if(tick>p.endTick) PlaybackPlan(p.project,tick) else p,tick
        ) else {
            stoppedTick=tick
            true
        }
    }

    fun stop()=synchronized(lock) {
        cancelLocked()
        stoppedTick=0
        engine.allNotesOff()
        Unit
    }

    fun setMetronome(enabled: Boolean)=synchronized(lock) {
        metronome=enabled
        Unit
    }

    override fun close()=synchronized(lock) {
        if(!closed) {
            closed=true
            cancelLocked()
            engine.allNotesOff()
            scheduler.shutdownNow()
        }
        Unit
    }
}
