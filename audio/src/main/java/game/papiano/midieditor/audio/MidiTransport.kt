package game.papiano.midieditor.audio

import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiProject
import java.io.Closeable
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal data class TimedMidiMessage(val tick: Long, val microseconds: Long, val message: MidiMessage.Channel)
private fun pack(m:MidiMessage.Channel)=m.status or (m.data1 shl 8) or (m.data2 shl 16)

/** Immutable schedule cached per exact project revision; same-tick events share time conversion. */
internal class PlaybackSchedule(val project:MidiProject) {
    val events=buildList {
        var lastTick=-1L
        var lastUs=0L
        for(entry in project.timeline()){
            val m=entry.event.message as? MidiMessage.Channel ?: continue
            if(lastTick!=entry.event.tick){lastTick=entry.event.tick;lastUs=project.microsAtTick(lastTick)}
            add(TimedMidiMessage(lastTick,lastUs,m))
        }
    }
    val packed=IntArray(events.size){pack(events[it].message)}
    private data class Meter(val tick:Long,val numerator:Int,val denominator:Long)
    private val meters=buildList {
        add(Meter(0,4,4))
        for(e in project.timeSignatureEvents()){
            val denominator=e.denominator?:continue
            if(denominator<=0L || e.numerator<=0)continue
            if(last().tick==e.tick)removeAt(lastIndex)
            add(Meter(e.tick,e.numerator,denominator.coerceAtMost(project.ppq*4L)))
        }
    }
    fun firstAtOrAfter(tick:Long):Int {
        var low=0;var high=events.size
        while(low<high){val mid=(low+high) ushr 1;if(events[mid].tick<tick)low=mid+1 else high=mid}
        return low
    }
    fun nextBeat(fromTick:Long):Pair<Long,Boolean> {
        var low=0;var high=meters.lastIndex
        while(low<high){val mid=(low+high+1) ushr 1;if(meters[mid].tick<=fromTick)low=mid else high=mid-1}
        val meter=meters[low]
        val q=project.ppq*4L;val d=meter.denominator
        val delta=fromTick-meter.tick
        // Next absolute beat = ceil(delta*d/q). Use quotient/remainder so
        // odd PPQ never accumulates roundoff and large seek positions cannot overflow.
        val beat=(delta/q)*d+((delta%q)*d+q-1)/q
        val whole=beat/d
        val rest=(beat%d)*q/d
        val max=Long.MAX_VALUE-meter.tick
        val result=if(rest>max || whole>(max-rest)/q)Long.MAX_VALUE else meter.tick+whole*q+rest
        if(low<meters.lastIndex && meters[low+1].tick<=result)return meters[low+1].tick to true
        return result to (beat%meter.numerator.toLong()==0L)
    }
}

internal class PlaybackPlan(val project:MidiProject,minimumEndTick:Long=0L,
    internal val schedule:PlaybackSchedule=PlaybackSchedule(project)) {
    val rewindAtEnd=minimumEndTick<=project.durationTicks
    val endTick=maxOf(project.durationTicks,minimumEndTick)
    val endUs=project.microsAtTick(endTick)
    val events get()=schedule.events
    fun firstAtOrAfter(tick:Long)=schedule.firstAtOrAfter(tick)
    fun nextBeat(fromTick:Long)=schedule.nextBeat(fromTick)
}

/** Playback sync never waits on a schedule build, seek scan, or audio-command lock. */
/** Frozen monotonic clock from the same epoch and tempo map used to play the backing track.
 * Captured once when arming; asynchronous delivery, a later pause or a new take cannot retime it. */
class MidiCaptureClock internal constructor(private val project:MidiProject,private val startNs:Long,
    private val startUs:Long,private val endTick:Long) {
    fun tickAt(nanos:Long):Long {
        val elapsed=(nanos-startNs).coerceAtLeast(0L)/1000L
        val us=if(elapsed>Long.MAX_VALUE-startUs)Long.MAX_VALUE else startUs+elapsed
        return project.tickAtMicros(us).coerceAtMost(endTick)
    }
}
private data class PositionSnapshot(
    val stopped:Long=0L,val project:MidiProject?=null,val startNs:Long=0L,
    val startUs:Long=0L,val endTick:Long=0L
) {
    fun tick():Long {
        val p=project?:return stopped
        val elapsed=((System.nanoTime()-startNs).coerceAtLeast(0L))/1000L
        val us=if(elapsed>Long.MAX_VALUE-startUs)Long.MAX_VALUE else startUs+elapsed
        return p.tickAtMicros(us).coerceAtMost(endTick)
    }
}

internal interface PlaybackOutput {
    val isReady:Boolean
    fun send(status:Int,data1:Int,data2:Int):Boolean
    fun sendBatch(messages:IntArray,from:Int,count:Int):Boolean {
        for(i in from until from+count){val m=messages[i];if(!send(m and 255,(m ushr 8) and 127,(m ushr 16) and 127))return false}
        return true
    }
    fun resetChannels():Boolean
    fun allNotesOff():Boolean
    fun click(accent:Boolean):Boolean
}

/**
 * MIDI realtime preview on a monotonic clock. Plan construction and seek restoration happen
 * outside the short transport lock; UI callers may dispatch play/seek to a background thread.
 * Scheduler sleeps until the next actual MIDI/click deadline (or a 50ms health check), rather
 * than doing tempo conversions at 500 Hz during silent gaps.
 */
class MidiTransport internal constructor(private val engine:PlaybackOutput):Closeable {
    constructor(engine:SoundFontEngine):this(object:PlaybackOutput {
        override val isReady get()=engine.isReady
        override fun send(status:Int,data1:Int,data2:Int)=engine.send(status,data1,data2)
        override fun sendBatch(messages:IntArray,from:Int,count:Int)=engine.sendBatch(messages,from,count)
        override fun resetChannels()=engine.resetChannels()
        override fun allNotesOff()=engine.allNotesOff()
        override fun click(accent:Boolean)=engine.click(accent)
    })
    private val lock=Any()
    private val scheduler=ScheduledThreadPoolExecutor(1){r->Thread(r,"MiniDAW-transport").apply{isDaemon=true}}.apply{removeOnCancelPolicy=true}
    private var future:ScheduledFuture<*>?=null
    private var plan:PlaybackPlan?=null
    @Volatile private var cachedSchedule:PlaybackSchedule?=null
    @Volatile private var position=PositionSnapshot()
    private var request=0L
    private var wakeToken=0L
    private var startNs=0L
    private var startUs=0L
    private var cursor=0
    private var stoppedTick=0L
    private var clickTick=0L
    private var clickUs=Long.MAX_VALUE
    private var clickAccent=true
    private var metronome=false
    private var closed=false
    @Volatile var isPlaying=false
        private set
    @Volatile var lastError:String?=null
        private set
    @Volatile internal var scheduledWakeCount=0L
        private set
    val positionTick:Long get()=position.tick()
    fun captureClock():MidiCaptureClock?=position.let{snap->snap.project?.let{MidiCaptureClock(it,snap.startNs,snap.startUs,snap.endTick)}}

    private fun currentUs():Long {
        val elapsed=((System.nanoTime()-startNs).coerceAtLeast(0L))/1000L
        return if(elapsed>Long.MAX_VALUE-startUs)Long.MAX_VALUE else startUs+elapsed
    }
    private fun publishStopped() {position=PositionSnapshot(stoppedTick)}
    private fun publishPlaying(p:PlaybackPlan) {
        position=PositionSnapshot(stoppedTick,p.project,startNs,startUs,p.endTick)
    }

    // Reserve synchronously at the UI intent, before dispatching any cold project projection.
    // Stop, pause, close or a newer intent invalidates a worker even before it enters play.
    fun reserveRequest():Long = synchronized(lock){++request}

    /** Reuse an existing schedule even if recording extends endTick or playback resumes. */
    fun play(project:MidiProject,tick:Long=0L,minimumEndTick:Long=0L):Boolean {
        return playReserved(reserveRequest(),project,tick,minimumEndTick)
    }

    fun playReserved(ticket:Long,project:MidiProject,tick:Long=0L,minimumEndTick:Long=0L):Boolean {
        synchronized(lock){
            if(closed || ticket!=request || tick<0L || minimumEndTick<0L)return false
            if(isPlaying){stoppedTick=positionTick;cancelLocked();engine.allNotesOff()}else cancelLocked()
            if(!engine.isReady){lastError="Audio output is not ready.";return false}
        }
        // A large file is built outside the scheduler/UI-position lock.
        val audible=project.playbackView()
        val origin=if(minimumEndTick==0L && tick>=audible.durationTicks)0L else tick
        val schedule=cachedSchedule?.takeIf{it.project===audible}?:PlaybackSchedule(audible)
        val p=PlaybackPlan(audible,maxOf(origin,minimumEndTick),schedule)
        val restore=audible.seekMessages(origin)
        return synchronized(lock){
            if(closed || ticket!=request)return@synchronized false
            cachedSchedule=schedule
            beginLocked(p,origin,restore)
        }
    }

    private fun beginLocked(p:PlaybackPlan,tick:Long,restore:List<MidiMessage.Channel>):Boolean {
        cancelLocked()
        plan=p;stoppedTick=tick;publishStopped()
        if(!engine.isReady){lastError="Audio output is not ready.";return false}
        if(restore.size>=15000){engine.allNotesOff();lastError="Too many preceding controller events for reliable seek.";return false}
        if(!engine.resetChannels()){lastError="Could not reset MIDI playback.";return false}
        if(restore.isNotEmpty() && !engine.sendBatch(IntArray(restore.size){pack(restore[it])},0,restore.size)){
            engine.allNotesOff();lastError="MIDI playback setup overflowed.";return false
        }
        startUs=p.project.microsAtTick(tick);startNs=System.nanoTime()
        cursor=p.firstAtOrAfter(tick)
        setNextBeatLocked(p,tick)
        lastError=null;isPlaying=true;publishPlaying(p)
        // Time-zero events enter the queue immediately.
        pumpLocked()
        if(isPlaying)scheduleNextLocked()
        return lastError==null
    }

    private fun setNextBeatLocked(p:PlaybackPlan,fromTick:Long) {
        val beat=p.nextBeat(fromTick)
        clickTick=beat.first
        clickAccent=beat.second
        clickUs=if(clickTick<=p.endTick)p.project.microsAtTick(clickTick) else Long.MAX_VALUE
    }

    private fun pumpLocked() {
        val p=plan?:return
        if(!engine.isReady){stoppedTick=positionTick;lastError="Audio output disconnected.";cancelLocked();return}
        val now=currentUs();val limit=minOf(now,p.endUs)
        val first=cursor
        while(cursor<p.events.size && p.events[cursor].microseconds<=limit)cursor++
        if(cursor>first && !engine.sendBatch(p.schedule.packed,first,cursor-first)){
            stoppedTick=positionTick;lastError="MIDI playback queue overflowed.";engine.allNotesOff();cancelLocked();return
        }
        if(metronome && clickTick<=p.endTick && clickUs<=limit){
            // If a thread stalls, skip old click deadlines rather than emit a burst.
            var accent=clickAccent
            val current=p.project.tickAtMicros(limit).coerceAtMost(p.endTick)
            if(clickTick<Long.MAX_VALUE){
                var next=p.nextBeat(clickTick+1)
                if(next.first<=current && next.first<Long.MAX_VALUE){
                    val around=p.nextBeat(current)
                    next=if(around.first==current && current<Long.MAX_VALUE)p.nextBeat(current+1)else around
                    accent=around.first==current && around.second
                }
                clickTick=next.first;clickAccent=next.second
                clickUs=if(clickTick<=p.endTick)p.project.microsAtTick(clickTick)else Long.MAX_VALUE
            }else clickUs=Long.MAX_VALUE
            engine.click(accent)
        }
        if(now>=p.endUs){stoppedTick=if(p.rewindAtEnd)0L else p.endTick;engine.allNotesOff();cancelLocked()}
    }

    private fun scheduleNextLocked() {
        if(!isPlaying || closed)return
        val p=plan?:return
        val nextEvent=p.events.getOrNull(cursor)?.microseconds?:Long.MAX_VALUE
        val deadline=minOf(nextEvent,if(metronome)clickUs else Long.MAX_VALUE,p.endUs)
        val delay=(deadline-currentUs()).coerceIn(0L,50_000L)
        future?.cancel(false)
        val token=++wakeToken
        future=scheduler.schedule({
            synchronized(lock){
                if(!isPlaying || closed || token!=wakeToken)return@synchronized
                scheduledWakeCount++
                future=null
                pumpLocked()
                if(isPlaying)scheduleNextLocked()
            }
        },delay,TimeUnit.MICROSECONDS)
    }
    private fun cancelLocked(){
        publishStopped();isPlaying=false;wakeToken++;future?.cancel(false);future=null
    }

    fun pause()=synchronized(lock){
        request++
        if(isPlaying)stoppedTick=positionTick
        cancelLocked();engine.allNotesOff();Unit
    }

    /** Restore only once for a committed seek. A stopped cursor is inexpensive. */
    fun seek(tick:Long):Boolean {
        return seekReserved(reserveRequest(),tick)
    }

    fun seekReserved(ticket:Long,tick:Long):Boolean {
        val p:PlaybackPlan
        synchronized(lock){
            if(closed || ticket!=request || tick<0L)return false
            val current=plan
            if(!isPlaying || current==null){stoppedTick=tick;publishStopped();return true}
            if(tick>=current.endTick && current.rewindAtEnd){stoppedTick=0;cancelLocked();engine.allNotesOff();return true}
            p=if(tick>current.endTick)PlaybackPlan(current.project,tick,current.schedule)else current
            stoppedTick=tick;cancelLocked();engine.allNotesOff()
        }
        val restore=p.project.seekMessages(tick)
        return synchronized(lock){if(closed || ticket!=request)false else beginLocked(p,tick,restore)}
    }
    fun stop()=synchronized(lock){request++;stoppedTick=0;cancelLocked();engine.allNotesOff();Unit}
    fun setMetronome(enabled:Boolean)=synchronized(lock){
        if(metronome!=enabled){
            metronome=enabled
            if(isPlaying){
                val p=plan
                if(enabled && p!=null){val tick=positionTick;setNextBeatLocked(p,if(tick<Long.MAX_VALUE)tick+1 else tick)}
                scheduleNextLocked()
            }
        }
        Unit
    }
    override fun close()=synchronized(lock){
        if(!closed){request++;closed=true;cancelLocked();engine.allNotesOff();cachedSchedule=null;plan=null;scheduler.shutdownNow()}
        Unit
    }
}
