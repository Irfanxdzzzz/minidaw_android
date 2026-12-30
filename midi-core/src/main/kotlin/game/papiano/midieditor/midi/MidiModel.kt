package game.papiano.midieditor.midi

import java.math.BigInteger
import java.util.PriorityQueue

/** Tick-domain SMF data. Channels are zero-based (0..15), status bytes are unsigned. */
sealed interface MidiMessage {
    data class Channel(val status: Int, val data1: Int, val data2: Int = 0) : MidiMessage {
        init {
            require(status in 0x80..0xef && data1 in 0..127 && data2 in 0..127)
            require(((status and 0xf0) != 0xc0 && (status and 0xf0) != 0xd0) || data2 == 0)
        }
        val command: Int get() = status and 0xf0
        val channel: Int get() = status and 15
        val isNoteOn: Boolean get() = command == 0x90 && data2 > 0
        val isNoteOff: Boolean get() = command == 0x80 || (command == 0x90 && data2 == 0)
    }
    data class Meta(val type: Int, val data: List<Int>) : MidiMessage {
        init { require(type in 0..127 && data.all { it in 0..255 }) }
    }
    data class SysEx(val status: Int, val data: List<Int>) : MidiMessage {
        init { require(status == 0xf0 || status == 0xf7); require(data.all { it in 0..255 }) }
    }
}

data class MidiEvent(val tick: Long, val id: Long, val message: MidiMessage) {
    init { require(tick >= 0 && id >= 0) }
}
data class MidiTrack(val id: Long, val name: String, val events: List<MidiEvent>) {
    init { require(id >= 0) }
    /** Reuse immutable source ordering/ID lookup when another track is edited. */
    internal val orderedEvents: List<MidiEvent> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        if ((1 until events.size).any { events[it].tick < events[it - 1].tick }) events.sortedBy { it.tick } else events
    }
    /** Already collected during required event-ID validation; no scan on touch/navigation. */
    val channelNumbers: List<Int> get() = summary.channels
    /** Channels this source plays, or the explicit channel prefix of an authored empty source.
     * Setup/program/control data is still accessible through channelNumbers and the raw events. */
    val arrangementChannels: List<Int> get() = summary.arrangementChannels
    internal fun claimsInstrument(channel: Int) =
        channel in arrangementChannels || (summary.patchMask and (1 shl channel)) != 0
    /** Our private, non-musical SMF row retains a channel after its last child is removed.
     * Both the marker and absence of notes are required; imported instrument names are not guessed. */
    val isChannelSetup: Boolean get() = summary.setupShell
    val hasChannelEvents: Boolean get() = summary.hasChannelEvents
    internal val sustainRowChannel: Int? get() = summary.pedalChannel
    internal val summary: TrackSummary by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val ids = LongArray(events.size)
        var end = 0L
        var sorted = true
        var pedalOnly = true
        var pedalMarker = false
        var setupShell = false
        var takeMarker = false
        var channelMask = 0
        var noteMask = 0
        var patchMask = 0
        var pedalMask = 0
        var prefix: Int? = null
        for ((i, e) in events.withIndex()) {
            when (val m = e.message) {
                is MidiMessage.Channel -> {
                    channelMask = channelMask or (1 shl m.channel)
                    if(m.isNoteOn)noteMask=noteMask or (1 shl m.channel)
                    if(m.command==0xc0 || (m.command==0xb0 && (m.data1==0 || m.data1==32)))
                        patchMask=patchMask or (1 shl m.channel)
                    if(m.command==0xb0 && m.data1==64)pedalMask=pedalMask or (1 shl m.channel) else pedalOnly=false
                }
                is MidiMessage.Meta -> when(m.type){
                    0x20 -> if(prefix==null)prefix=m.data.singleOrNull()?.takeIf{it in 0..15}
                    0x04 -> {if(m.data==CHANNEL_SETUP_MARKER)setupShell=true;if(m.data==PEDAL_INSTRUMENT)pedalMarker=true;if(m.data==RECORDED_TAKE_INSTRUMENT)takeMarker=true}
                    else -> Unit
                }
                else -> Unit
            }
            ids[i] = e.id
            if (i > 0 && ids[i - 1] > e.id) sorted = false
            end = maxOf(end, e.tick)
        }
        if (!sorted) ids.sort()
        for (i in 1 until ids.size) require(ids[i] != ids[i - 1]) { "Duplicate MIDI event ID" }
        val channels = if (channelMask != 0) (0 until 16).filter { channelMask and (1 shl it) != 0 } else listOfNotNull(prefix)
        val playable = if(noteMask!=0)(0 until 16).filter { noteMask and (1 shl it)!=0 } else listOfNotNull(prefix)
        TrackSummary(ids, ids.firstOrNull() ?: Long.MAX_VALUE, ids.lastOrNull() ?: -1L, end, channels, playable, patchMask, channelMask != 0, pedalMask, takeMarker, setupShell && noteMask==0,
            channels.singleOrNull()?.takeIf{!setupShell && !takeMarker && (pedalMarker || (pedalOnly && channelMask!=0))})
    }
    private val byId by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { events.associateBy { it.id } }
    internal fun eventById(eventId: Long): MidiEvent? = byId[eventId]

    internal val controlEvents: List<MidiEvent> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        orderedEvents.filter { e ->
            val m = e.message as? MidiMessage.Channel
            m != null && (m.command == 0xb0 || m.command == 0xc0 || m.command == 0xe0)
        }
    }
    internal val metaEvents: List<MidiEvent> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        orderedEvents.filter { it.message is MidiMessage.Meta }
    }
    internal val noteBuckets: List<MidiNoteIndex.Bucket> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MidiNoteIndex.buildBuckets(localNotes.notes)
    }
    private val localNotesById by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        localNotes.notes.associateBy { it.onEventId }
    }
    internal fun localNoteById(id: Long): MidiNote? = localNotesById[id]

    /** Common conforming tracks can be paired independently and cached across project revisions. */
    internal val localNotes: NoteAnalysis by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val pending = arrayOfNulls<ArrayDeque<MidiEvent>>(16 * 128)
        val result = ArrayList<MidiNote>()
        val unmatched = ArrayList<TrackEvent>()
        for (e in orderedEvents) {
            val msg = e.message as? MidiMessage.Channel ?: continue
            if (!msg.isNoteOn && !msg.isNoteOff) continue
            val slot = msg.channel * 128 + msg.data1
            if (msg.isNoteOn) {
                val queue = pending[slot] ?: ArrayDeque<MidiEvent>().also { pending[slot] = it }
                queue.addLast(e)
            } else {
                val queue = pending[slot]
                val on = if (queue != null && queue.isNotEmpty()) queue.removeFirst() else null
                if (on == null) unmatched.add(TrackEvent(id, e))
                else {
                    val m = on.message as MidiMessage.Channel
                    result.add(MidiNote(id, on.id, e.id, m.channel, m.data1, on.tick, e.tick, m.data2))
                }
            }
        }
        pending.forEach { q -> q?.forEach { unmatched.add(TrackEvent(id, it)) } }
        val order = compareBy<MidiNote> { it.startTick }.thenBy { it.onEventId }
        val ordered = if ((1 until result.size).any { order.compare(result[it-1], result[it]) > 0 })
            result.sortedWith(order) else result
        NoteAnalysis(ordered, unmatched.sortedWith(compareBy<TrackEvent> { it.event.tick }.thenBy { it.event.id }))
    }
}
internal val CHANNEL_SETUP_MARKER=midiText("MiniDAW.ChannelSetup.v1")
internal val PEDAL_INSTRUMENT=midiText("Sustain Pedal")
internal val RECORDED_TAKE_INSTRUMENT=midiText("Recorded Take")
internal data class TrackSummary(val ids: LongArray, val minId: Long, val maxId: Long, val endTick: Long, val channels: List<Int>, val arrangementChannels: List<Int>, val patchMask:Int, val hasChannelEvents: Boolean,val pedalMask:Int,val recorded:Boolean,val setupShell:Boolean,val pedalChannel:Int?)
data class TrackEvent(val trackId: Long, val event: MidiEvent)

data class MidiNote(
    val trackId: Long, val onEventId: Long, val offEventId: Long,
    val channel: Int, val key: Int, val startTick: Long, val endTick: Long,
    val velocity: Int, val offTrackId: Long = trackId
) {
    init {
        require(channel in 0..15 && key in 0..127 && velocity in 1..127)
        require(startTick>=-MAX_TICK && endTick >= startTick)
    }
}

data class TempoEvent(
    val tick: Long, val microsecondsPerQuarter: Int, val trackId: Long, val eventId: Long
) {
    val bpm: Double get() = 60_000_000.0 / microsecondsPerQuarter
}
data class TimeSignatureEvent(
    val tick: Long, val numerator: Int, val denominatorExponent: Int,
    val clocksPerClick: Int, val thirtySecondsPerQuarter: Int, val trackId: Long, val eventId: Long
) {
    val denominator: Long? get() = if (denominatorExponent < 63) 1L shl denominatorExponent else null
}
data class ChannelState(
    val channel: Int, val bankMsb: Int = 0, val bankLsb: Int = 0, val program: Int = 0,
    val volume: Int = 100, val pan: Int = 64, val sustain: Int = 0,
    val controls: Map<Int, Int> = emptyMap(), val pitchBend: Int = 8192
)
data class NoteAnalysis(val notes: List<MidiNote>, val unmatched: List<TrackEvent>)

/**
 * No inferred hand splits or timing quantization. Source tracks remain independent of MIDI channels.
 * A track may contain multiple channels; many tracks can share one channel.
 * Each event ID is unique within the project. Lists are immutable snapshots by contract.
 */
data class MidiProject(
    val name: String,
    val ppq: Int,
    val tracks: List<MidiTrack>,
    val headerExtra: List<Int> = emptyList(),
    val clipLayout: List<MidiClip> = emptyList(),
    val committedTakeId:String?=null,
    val ownedNotes:List<OwnedMidiNote> = emptyList()
) {
    init {
        require(clipLayout.size<=65536){"Too many arrangement clips"}
        if(clipLayout.isNotEmpty()){
            val ids=tracks.mapTo(HashSet()){it.id}
            clipLayout.groupBy{it.trackId}.forEach{(id,row)->require(id in ids){"Unknown clip track"};validateClips(row)}
        }
        require(ppq in 1..32767)
        require(tracks.isNotEmpty() && tracks.size <= 65535)
        require(headerExtra.all { it in 0..255 })
        require(tracks.map { it.id }.toSet().size == tracks.size)
        // Track summaries are cached on immutable tracks. Most imported tracks have disjoint
        // event-ID ranges; check overlaps only, and fall back to a linear global set for dense
        // interleaving. This retains public uniqueness validation without scanning all tracks on
        // every single-track edit.
        val ranges = tracks.map { it.summary }.filter { it.ids.isNotEmpty() }.sortedBy { it.minId }
        val active = ArrayList<TrackSummary>()
        var work = 0L
        val total = ranges.sumOf { it.ids.size.toLong() }
        var fallback = false
        outer@ for (next in ranges) {
            active.removeAll { it.maxId < next.minId }
            for (prior in active) {
                work += minOf(prior.ids.size, next.ids.size)
                if (work > total * 2) { fallback = true; break@outer }
                val smaller = if (prior.ids.size <= next.ids.size) prior.ids else next.ids
                val larger = if (prior.ids.size <= next.ids.size) next.ids else prior.ids
                require(smaller.none { larger.binarySearch(it) >= 0 }) { "Duplicate MIDI event ID" }
            }
            active.add(next)
        }
        if(ownedNotes.isNotEmpty()){
            require(ownedNotes.size.toLong()*2+total<=MidiCodec.MAX_EVENTS){"Project exceeds MIDI event limit"}
            val oids=HashSet<Long>()
            val owners=clipLayout.mapTo(HashSet()){it.trackId to it.id}
            val tids=tracks.mapTo(HashSet()){it.id}
            require(ownedNotes.sumOf{it.spans.size.toLong()}<=MidiCodec.MAX_EVENTS)
            for(n in ownedNotes){
                require(n.note.trackId in tids && n.note.offTrackId in tids && n.spans.all{n.note.trackId to it.clipId in owners})
                require(n.spans.zipWithNext().all{(a,b)->a.until<=b.from} && n.spans.distinctBy{it.clipId}.size==n.spans.size)
                for(id in listOf(n.note.onEventId,n.note.offEventId))
                    require(id>=0 && oids.add(id)){"Duplicate private note ID"}
            }
            val lo=oids.min();val hi=oids.max()
            require(ranges.none{r->r.maxId>=lo && r.minId<=hi && r.ids.any{it in oids}}){"Private note ID collides with source MIDI"}
        }
        if (fallback) {
            val ids = HashSet<Long>()
            ranges.forEach { r -> r.ids.forEach { require(ids.add(it)) { "Duplicate MIDI event ID" } } }
        }
    }
    // Take-local recorded CC64 always remains on the live timeline.
    fun isRecordedTake(id:Long):Boolean=tracksById[id]?.summary?.recorded==true
    private val recordedPedals by lazy { tracks.fold(0){mask,t->if(t.summary.recorded)mask or t.summary.pedalMask else mask} }
    /** Only actual take-owned CC64 can project synthetic boundaries; note-only takes cannot. */
    fun hasRecordedPedal(channel:Int):Boolean {
        require(channel in 0..15)
        return recordedPedals and (1 shl channel)!=0
    }
    /** Find an existing raw backing owner. Never turn a recorded note row into a pedal take
     * merely because its note shares an edit tick or it is first in the arrangement. */
    fun backingPedalTrackId(preferredTrackId:Long,channel:Int):Long? {
        require(channel in 0..15)
        val preferred=tracksById[preferredTrackId]?.takeIf{!it.summary.recorded && channel in it.channelNumbers}
        val bit=1 shl channel
        return sustainTrackForChannel(channel)
            ?: preferred?.takeIf{it.summary.pedalMask and bit!=0}?.id
            ?: tracks.firstOrNull{!it.summary.recorded && it.summary.pedalMask and bit!=0}?.id
            ?: preferred?.id ?: tracks.firstOrNull{!it.summary.recorded && channel in it.channelNumbers}?.id
    }
    private val authoredRows by lazy { clipLayout.mapTo(HashSet()){it.trackId} }
    private val markedPedalRows by lazy { tracks.filter{t->t.metaEvents.any{e->
        val m=e.message as? MidiMessage.Meta;m?.type==0x04 && m.data==PEDAL_INSTRUMENT
    }}.mapTo(HashSet()){it.id} }
    /** Preserve the canonical editable lane even when adding another channel controller changes
     * a source track's inferred shape. Aliased imported rows remain in the original SMF. */
    private val explicitPedalRows by lazy { clipLayout.asSequence().filter { it.pedalOwner }.map { it.trackId }.toSet() }
    private fun pedalCandidate(id:Long):Int? {
        val track=tracksById[id]?:return null
        return if(id in explicitPedalRows)track.channelNumbers.singleOrNull() else track.sustainRowChannel
    }
    private val canonicalPedals by lazy {
        val rows=HashMap<Int,Long>()
        // Explicit authorship wins, then a marked native lane, then original track order.
        for(t in tracks)pedalCandidate(t.id)?.let { rows.putIfAbsent(it,t.id) }
        for(t in tracks)if(t.id in markedPedalRows)pedalCandidate(t.id)?.let { rows[it]=t.id }
        for(t in tracks)if(t.id in explicitPedalRows)pedalCandidate(t.id)?.let { ch ->
            require(rows[ch] !in explicitPedalRows || rows[ch]==t.id){"Multiple editable pedal lanes on a channel"}
            rows[ch]=t.id
        }
        rows
    }
    fun pedalLaneForTrack(id:Long):Long?=pedalCandidate(id)?.let { canonicalPedals[it] }
    fun sustainChannelForTrack(id:Long):Int?=pedalCandidate(id)?.takeIf { canonicalPedals[it]==id }
    fun sustainTrackForChannel(channel:Int):Long?=canonicalPedals[channel]
    fun isDedicatedPedalTrack(id:Long):Boolean=pedalLaneForTrack(id)?.let { owner ->
        owner!=id || id in markedPedalRows || id in authoredRows
    } ?: false
    internal val editRanges by lazy { ClipEditRanges(clipLayout) }
    internal val clipsByKey by lazy { clipLayout.associateBy{it.trackId to it.id} }
    internal val ownedByOn by lazy { ownedNotes.associateBy{it.note.onEventId} }
    private val ownedByOff by lazy { ownedNotes.associateBy{it.note.offEventId} }
    private val rollIndexes=java.util.concurrent.ConcurrentHashMap<Pair<Long,Long>,MidiNoteIndex>()
    fun rollNoteIndex(trackId:Long,clipId:Long):MidiNoteIndex {
        val row=clipsForTrack(trackId); val c=row.firstOrNull{it.id==clipId}?:return noteIndex
        if(row.size==1 && ownedNotes.isEmpty() && c.sourceStart==0L && c.sourceEnd==Long.MAX_VALUE)return noteIndex
        return rollIndexes.computeIfAbsent(trackId to clipId){
            val raw=if(c.sourceStart<c.sourceEnd)rawNoteIndex.query(trackId,c.sourceStart,c.sourceEnd) else emptyList()
            val privateNotes=ownedByClip[trackId to clipId].orEmpty().mapNotNull{(o,s)->
                o.note.takeIf{n->n.startTick<s.until && (n.endTick>s.from || n.startTick==n.endTick && n.startTick>=s.from)}
            }
            MidiNoteIndex(if(privateNotes.isEmpty())raw else (raw+privateNotes).sortedWith(compareBy<MidiNote>{it.startTick}.thenBy{it.onEventId}))
        }
    }
    private val ownedByClip by lazy {
        ownedNotes.flatMap{o->o.spans.map{s->(o.note.trackId to s.clipId) to (o to s)}}.groupBy({it.first},{it.second})
    }
    /** Exact source-local slices used to paint/select a single audible arrangement block. */
    fun isClipOwnedNote(trackId:Long,clipId:Long,noteId:Long):Boolean = ownedByOn[noteId]?.let{o->
        o.note.trackId==trackId && o.spans.any{it.clipId==clipId}
    }==true
    fun visibleClipNotes(trackId:Long,clipId:Long,projectStart:Long=0,projectEnd:Long=MAX_TICK+1):List<MidiNote>{
        val c=clipsByKey[trackId to clipId]?.takeUnless{it.deleted}?:clipsForTrack(trackId).firstOrNull{it.id==clipId}?:return emptyList()
        val lo=maxOf(c.startTick,projectStart)-c.offset;val hi=minOf(c.endTick,projectEnd)-c.offset
        val a=maxOf(c.sourceStart,lo);val b=minOf(c.sourceEnd,hi)
        fun clip(n:MidiNote,x:Long,y:Long):MidiNote?{
            val st=maxOf(n.startTick,x);val en=minOf(n.endTick,y)
            if(st<en || n.startTick==n.endTick && n.startTick in x until y)
                return if(st==n.startTick && en==n.endTick)n else n.copy(startTick=st,endTick=en)
            return null
        }
        val point=projectStart==projectEnd && projectStart in c.startTick until c.endTick
        if(point){
            val t=projectStart-c.offset
            val raw=if(t in c.sourceStart until c.sourceEnd)rawNoteIndex.query(trackId,t,t) else emptyList()
            val own=ownedByClip[trackId to clipId].orEmpty().mapNotNull{(o,s)->o.note.takeIf{n->t in s.from until s.until &&
                (t in n.startTick until n.endTick || n.startTick==t && n.endTick==t)}}
            return raw+own
        }
        val ordinary=if(a<b)rawNoteIndex.query(trackId,a,b).mapNotNull{n->clip(n,a,b)} else emptyList()
        val own=ownedByClip[trackId to clipId].orEmpty().mapNotNull{(o,s)->clip(o.note,maxOf(lo,s.from),minOf(hi,s.until))}
        return if(own.isEmpty())ordinary else (ordinary+own).sortedWith(compareBy<MidiNote>{it.startTick}.thenBy{it.onEventId})
    }
    fun rollNotes(trackId:Long,clipId:Long):List<MidiNote> = rollNoteIndex(trackId,clipId).notesForTrack(trackId)
    fun rollBounds(trackId:Long,clipId:Long):LongRange? {
        val c=clipsForTrack(trackId).firstOrNull{it.id==clipId}?:return null
        var lo=c.startTick-c.offset;var hi=c.endTick-c.offset
        for((o,s) in ownedByClip[trackId to clipId].orEmpty()) {
            lo=minOf(lo,maxOf(s.from,o.note.startTick));hi=maxOf(hi,minOf(s.until,o.note.endTick))
        }
        return lo..hi
    }
    private val arrangement by lazy { ClipArrangement(this) }
    private val audible by lazy { arrangement.render() }
    fun clipsForTrack(trackId: Long): List<MidiClip> = arrangement.clipsFor(trackId)
    fun playbackView(): MidiProject = if (clipLayout.isEmpty()) this else audible
    val playbackDurationTicks: Long get() = playbackView().durationTicks
    /** Viewport geometry only; does not project, intersect or copy any notes/controllers. */
    val geometryEndTicks: Long by lazy { maxOf(durationTicks,clipLayout.maxOfOrNull{it.endTick} ?: 0L) }
    fun sourceTickForTimeline(trackId: Long, tick: Long): Long = arrangement.toSource(trackId,tick)
    /** Audible timeline slices. These retain raw event IDs for selection; not new mutable events. */
    fun visibleParts(n:MidiNote):List<MidiNote> = ownedByOn[n.onEventId]?.pieces(clipsByKey)
        ?.map{n.copy(startTick=it[0],endTick=it[1])} ?: arrangement.visibleParts(n)
    /** Whole-source destructive edits from arrangement must never remove a hidden slice. */
    fun requireWholeTimelineNotes(ids:Set<Long>) {
        for(id in ids) wholeTimelineClip(requireNotNull(noteIndex.byId(id)){"Note no longer exists"})
    }
    /** Return the one visible clip containing both untrimmed source endpoints, or null for an
     * unarranged track. Materialized splits may be edited only with explicit source intent. */
    internal fun wholeTimelineClip(note:MidiNote):MidiClip? {
        if(note.trackId !in authoredRows)return null
        val o=ownedByOn[note.onEventId]
        val clip=if(o==null)arrangement.wholeClip(note) else o.spans.firstNotNullOfOrNull{s->
            clipsByKey[note.trackId to s.clipId]?.takeIf{c->!c.deleted && note.startTick>=s.from && note.endTick<=s.until &&
                note.startTick+c.offset in c.startTick until c.endTick && note.endTick+c.offset<=c.endTick}
        }
        require(clip!=null){"This note is hidden, trimmed or crosses clips. Inspect the source note before changing it."}
        return clip
    }
    fun timelineTickForSource(trackId: Long, tick: Long): Long = arrangement.toTimeline(trackId,tick)
    private val tracksById by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { tracks.associateBy { it.id } }
    internal fun eventById(trackId: Long, eventId: Long): MidiEvent? = tracksById[trackId]?.eventById(eventId)
        ?: ownedByOff[eventId]?.takeIf{it.note.offTrackId==trackId}?.let{MidiEvent(it.note.endTick.coerceAtLeast(0),eventId,it.release())}
        ?: ownedByOn[eventId]?.takeIf{it.note.trackId==trackId}?.note?.let{MidiEvent(it.startTick.coerceAtLeast(0),eventId,MidiMessage.Channel(0x90 or it.channel,it.key,it.velocity))}
    internal val maxEventId: Long by lazy { maxOf(tracks.maxOf { it.summary.maxId },ownedNotes.maxOfOrNull{maxOf(it.note.onEventId,it.note.offEventId)}?:-1L) }
    val durationTicks: Long by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { tracks.maxOf { it.summary.endTick } }
    private fun mergedTimeline(selector: (MidiTrack)->List<MidiEvent>): List<TrackEvent> {
        // K-way merge filtered or complete sorted immutable source tracks. Tie-breaking by
        // track and in-track order preserves the original global source order exactly.
        if (tracks.size == 1) return selector(tracks[0]).map { TrackEvent(tracks[0].id, it) }
        data class Cursor(val trackIndex: Int, val events: List<MidiEvent>, var i: Int = 0)
        val queue = PriorityQueue<Cursor> { a, b ->
            val tick = a.events[a.i].tick.compareTo(b.events[b.i].tick)
            if (tick != 0) tick else a.trackIndex.compareTo(b.trackIndex)
        }
        var count = 0
        tracks.forEachIndexed { index, track ->
            val selected = selector(track)
            count += selected.size
            if (selected.isNotEmpty()) queue.add(Cursor(index, selected))
        }
        val out = ArrayList<TrackEvent>(count)
        while (queue.isNotEmpty()) {
            val c = queue.remove()
            out.add(TrackEvent(tracks[c.trackIndex].id, c.events[c.i++]))
            if (c.i < c.events.size) queue.add(c)
        }
        return out
    }
    private val sortedTimeline: List<TrackEvent> by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        mergedTimeline { it.orderedEvents }
    }
    private val metaTimeline by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { mergedTimeline { it.metaEvents } }
    internal fun orderedMetaEvents(): List<TrackEvent> = metaTimeline
    fun timeline(): List<TrackEvent> = sortedTimeline
    internal val locallyPaired by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { tracks.all { it.localNotes.unmatched.isEmpty() } }

    private val analysis: NoteAnalysis by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        // If every track is locally paired, global fallback never steals a note-off. Reuse
        // unchanged track pairings on edits. Genuine cross-track/unpaired sources use the
        // original source-ordered global algorithm below.
        if (locallyPaired) {
            if (tracks.size == 1) return@lazy tracks[0].localNotes
            data class Cursor(val notes: List<MidiNote>, var i: Int = 0)
            val order = compareBy<MidiNote> { it.startTick }.thenBy { it.onEventId }
            val queue = PriorityQueue<Cursor> { a,b -> order.compare(a.notes[a.i],b.notes[b.i]) }
            var count = 0
            for(t in tracks){
                val local=t.localNotes.notes
                count+=local.size
                if(local.isNotEmpty())queue.add(Cursor(local))
            }
            val notes=ArrayList<MidiNote>(count)
            while(queue.isNotEmpty()){
                val c=queue.remove();notes.add(c.notes[c.i++]);if(c.i<c.notes.size)queue.add(c)
            }
            return@lazy NoteAnalysis(notes, emptyList())
        }
        // Dual queues preserve same-source pairing as well as legal cross-track note-offs,
        // and avoid quadratic removal for files with many repeated same-pitch onsets.
        val pendingSlot = HashMap<Int, ArrayDeque<TrackEvent>>()
        val pendingTrack = HashMap<Pair<Long, Int>, ArrayDeque<TrackEvent>>()
        val alive = HashSet<Long>()
        val result = mutableListOf<MidiNote>()
        val unmatched = mutableListOf<TrackEvent>()
        fun next(queue: ArrayDeque<TrackEvent>?): TrackEvent? {
            if (queue == null) return null
            while (queue.isNotEmpty()) {
                val e = queue.removeFirst()
                if (e.event.id in alive) return e
            }
            return null
        }
        for (entry in timeline()) {
            val msg = entry.event.message as? MidiMessage.Channel ?: continue
            val slot = msg.channel * 128 + msg.data1
            val key = entry.trackId to slot
            if (msg.isNoteOn) {
                alive.add(entry.event.id)
                pendingSlot.getOrPut(slot) { ArrayDeque() }.addLast(entry)
                pendingTrack.getOrPut(key) { ArrayDeque() }.addLast(entry)
            } else if (msg.isNoteOff) {
                val local = pendingTrack[key]
                val global = pendingSlot[slot]
                val on = next(local) ?: next(global)
                if (on == null) {
                    unmatched.add(entry)
                } else {
                    alive.remove(on.event.id)
                    val onset = on.event.message as MidiMessage.Channel
                    result.add(MidiNote(on.trackId, on.event.id, entry.event.id, onset.channel,
                        onset.data1, on.event.tick, entry.event.tick, onset.data2, entry.trackId))
                }
                while (global != null && global.firstOrNull()?.event?.id?.let { it !in alive } == true) global.removeFirst()
                if (global?.isEmpty() == true) pendingSlot.remove(slot)
                if (local?.isEmpty() == true) pendingTrack.remove(key)
            }
        }
        if (alive.isNotEmpty()) unmatched.addAll(timeline().filter { it.event.id in alive })
        NoteAnalysis(result.sortedWith(compareBy<MidiNote> { it.startTick }.thenBy { it.onEventId }),
            unmatched.sortedWith(compareBy<TrackEvent> { it.event.tick }.thenBy { it.event.id }))
    }
    private val sourceAndOwned by lazy { if(ownedNotes.isEmpty())analysis.notes else (analysis.notes+ownedNotes.map{it.note}).sortedWith(compareBy<MidiNote>{it.startTick}.thenBy{it.onEventId}) }
    fun notes(): List<MidiNote> = sourceAndOwned
    val noteIndex:MidiNoteIndex by lazy { if(ownedNotes.isEmpty())rawNoteIndex else MidiNoteIndex(notes()) }
    internal val rawNoteIndex: MidiNoteIndex by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        if (!locallyPaired) MidiNoteIndex(analysis.notes)
        else MidiNoteIndex(null, tracks.associate { it.id to it.localNotes.notes },
            tracks.associate { it.id to it.noteBuckets }, deferredNotes = {analysis.notes}) { onsetId ->
            val track = tracks.firstOrNull { t ->
                val summary = t.summary
                onsetId in summary.minId..summary.maxId && summary.ids.binarySearch(onsetId) >= 0
            }
            track?.localNoteById(onsetId)
        }
    }
    val controlIndex: MidiControlIndex by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MidiControlIndex(mergedTimeline { it.controlEvents })
    }
    /** Unpaired events remain in the file; present them as warnings, never fabricate note ends. */
    fun unmatchedNoteEvents(): List<TrackEvent> = analysis.unmatched

    private val tempos by lazy(LazyThreadSafetyMode.PUBLICATION) {
        metaTimeline.mapNotNull { e ->
            val m = e.event.message as? MidiMessage.Meta ?: return@mapNotNull null
            if (m.type != 0x51 || m.data.size != 3) return@mapNotNull null
            val v = (m.data[0] shl 16) or (m.data[1] shl 8) or m.data[2]
            if (v == 0) null else TempoEvent(e.event.tick, v, e.trackId, e.event.id)
        }
    }
    fun tempoEvents(): List<TempoEvent> = tempos
    private val timeSignatures by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { metaTimeline.mapNotNull { e ->
        val m = e.event.message as? MidiMessage.Meta ?: return@mapNotNull null
        if (m.type != 0x58 || m.data.size != 4 || m.data[0] == 0) return@mapNotNull null
        TimeSignatureEvent(e.event.tick, m.data[0], m.data[1], m.data[2], m.data[3], e.trackId, e.event.id)
    } }
    fun timeSignatureEvents(): List<TimeSignatureEvent> = timeSignatures
    private val tempoMap by lazy(LazyThreadSafetyMode.PUBLICATION) { TempoMap(ppq, tempos) }
    fun bpmAt(tick: Long): Double = 60_000_000.0 / tempoMap.tempoAt(tick)
    fun microsAtTick(tick: Long): Long = tempoMap.microsAt(tick)
    fun tickAtMicros(micros: Long): Long = tempoMap.tickAt(micros)

    fun channelStateAt(channel: Int, tick: Long): ChannelState = controlIndex.stateAt(channel, tick)
    fun channelStateAt(tick: Long): List<ChannelState> {
        require(tick >= 0)
        return List(16) { channelStateAt(it, tick) }
    }

    /**
     * Restore messages strictly before seek tick; caller resets synth first and then schedules
     * original events >= seek tick. Compacts ordinary controller state; keeps ordered RPN/NRPN
     * and bank-select latch, including the bank at Program Change and pending bank afterward.
     * Active voices are retriggered; prior waveform/envelope position
     * cannot be reconstructed from MIDI. CC64-held released keys are reconstituted with note
     * on/off while the original pedal value is in effect.
     */
    fun seekMessages(tick: Long): List<MidiMessage.Channel> {
        require(tick >= 0)
        if (tick == 0L) return emptyList() // No state precedes the first event.
        data class Voice(val onset: MidiMessage.Channel, val patch:Int, var held: Boolean = true)
        // A bank select is pending until a Program Change. Existing voices keep the
        // preset with which they started even when later keys change instrument.
        val pendingBank=IntArray(16)
        val sounding=IntArray(16) // packed (latched bank << 7) | program
        val active = Array(16) { mutableListOf<Voice>() }
        val pedal = IntArray(16)
        // While the pedal is held, released voices stay in onset order until pedal-up.
        // Each pitch can resume its FIFO search instead of rescanning that whole prefix.
        // Small/no-pedal projects do not pay for per-key cursor tables.
        val releaseCursor = arrayOfNulls<IntArray>(16)
        val setup = mutableListOf<MidiMessage.Channel>()
        for (e in timeline()) {
            if (e.event.tick >= tick) break
            val m = e.event.message as? MidiMessage.Channel ?: continue
            val voices = active[m.channel]
            if (m.isNoteOn) {
                voices.add(Voice(m,sounding[m.channel]))
            } else if (m.isNoteOff) {
                val sustaining = pedal[m.channel] >= 64
                if (sustaining && voices.size > 512) {
                    val cursor = releaseCursor[m.channel] ?: IntArray(128).also { releaseCursor[m.channel] = it }
                    var i = cursor[m.data1]
                    while (i < voices.size) {
                        val v = voices[i++]
                        if (v.held && v.onset.data1 == m.data1) { v.held = false; break }
                    }
                    cursor[m.data1] = i
                } else {
                    val i = voices.indexOfFirst { it.held && it.onset.data1 == m.data1 }
                    if (i >= 0) {
                        if (sustaining) voices[i].held = false else voices.removeAt(i)
                    }
                }
            } else {
                setup.add(m)
                if(m.command==0xc0)sounding[m.channel]=(pendingBank[m.channel] shl 7) or m.data1
                if (m.command == 0xb0) {
                    when (m.data1) {
                        0 -> pendingBank[m.channel]=(m.data2 shl 7) or (pendingBank[m.channel] and 127)
                        32 -> pendingBank[m.channel]=(pendingBank[m.channel] and (127 shl 7)) or m.data2
                        64 -> {
                            if (m.data2 < 64 && pedal[m.channel] >= 64) {
                                voices.removeAll { !it.held }
                                releaseCursor[m.channel]?.fill(0)
                            }
                            pedal[m.channel] = m.data2
                        }
                        120 -> { voices.clear(); releaseCursor[m.channel]?.fill(0) }
                        121 -> { pedal[m.channel] = 0; voices.removeAll { !it.held }; releaseCursor[m.channel]?.fill(0) }
                        123, 124, 125, 126, 127 -> {
                            if (pedal[m.channel] >= 64) voices.forEach { it.held = false } else voices.clear()
                        }
                    }
                }
            }
        }
        val restored = compactChannelSetup(setup).toMutableList()
        for ((channel, voices) in active.withIndex()) {
            if(voices.isEmpty())continue
            var bank=pendingBank[channel]
            var patch=sounding[channel]
            fun bankTo(value:Int){
                if((bank ushr 7)!=(value ushr 7))restored.add(MidiMessage.Channel(0xb0 or channel,0,value ushr 7))
                if((bank and 127)!=(value and 127))restored.add(MidiMessage.Channel(0xb0 or channel,32,value and 127))
                bank=value
            }
            fun patchTo(value:Int){
                if(patch==value)return
                bankTo(value ushr 7)
                restored.add(MidiMessage.Channel(0xc0 or channel,value and 127))
                patch=value
            }
            // Pedal-held releases first, before retriggering still-held keys of the same pitch.
            for(v in voices)if(!v.held){
                patchTo(v.patch)
                restored.add(v.onset)
                restored.add(MidiMessage.Channel(0x80 or channel,v.onset.data1,0))
            }
            for(v in voices)if(v.held){patchTo(v.patch);restored.add(v.onset)}
            patchTo(sounding[channel])
            bankTo(pendingBank[channel])
        }
        return restored
    }

    // Ordinary controls can be restored from their final values. Parameter selection/data entry
    // (RPN/NRPN) are exceptions: increments/decrements are relative, so preserve their exact sequence.
    private fun compactChannelSetup(setup: List<MidiMessage.Channel>): List<MidiMessage.Channel> {
        if (setup.isEmpty()) return emptyList()
        val keep = BooleanArray(setup.size)
        val bank = Array(16) { IntArray(2) { -1 } }
        val latchedBank = Array(16) { IntArray(2) { -1 } }
        val program = IntArray(16) { -1 }
        val lastReset = IntArray(16) { -1 }
        setup.forEachIndexed { i, m ->
            when (m.command) {
                0xb0 -> when (m.data1) {
                    0 -> bank[m.channel][0] = i
                    32 -> bank[m.channel][1] = i
                    121 -> lastReset[m.channel] = i
                }
                0xc0 -> {
                    program[m.channel] = i
                    latchedBank[m.channel] = bank[m.channel].copyOf()
                }
            }
        }
        // Keep last ordinary control before the final reset and the last after it; synth-specific
        // reset behavior (e.g., retention of volume) is preserved by source order.
        val latest = HashMap<Int, Int>()
        val relative = setOf(6, 38, 96, 97, 98, 99, 100, 101)
        setup.forEachIndexed { i, m ->
            val c = m.channel
            val phase = if (i < lastReset[c]) 0 else 1
            val identity = when (m.command) {
                0xb0 -> when (m.data1) {
                    0, 32, 120, 123 -> -1
                    121 -> { keep[i] = true; -1 }
                    in relative -> { keep[i] = true; -1 }
                    else -> m.data1
                }
                0xa0 -> 128 + m.data1
                0xd0 -> 256
                0xe0 -> 257
                else -> -1
            }
            if (identity >= 0) latest[c * 1024 + phase * 512 + identity] = i
        }
        for (i in latest.values) keep[i] = true
        for (c in 0..15) {
            if (program[c] >= 0) keep[program[c]] = true
            for (i in bank[c] + latchedBank[c]) if (i >= 0) keep[i] = true
        }
        return setup.filterIndexed { i, _ -> keep[i] }
    }

    companion object {
        fun blank(name: String): MidiProject {
            val track = "Piano"
            return MidiProject(name, 480, listOf(MidiTrack(0, track, listOf(
                MidiEvent(0, 0, MidiMessage.Meta(0x03, midiText(track))),
                MidiEvent(0, 7, MidiMessage.Meta(0x20, listOf(0))),
                MidiEvent(0, 1, MidiMessage.Meta(0x51, listOf(7, 161, 32))), // 500000 microseconds/qn
                MidiEvent(0, 2, MidiMessage.Meta(0x58, listOf(4, 2, 24, 8))),
                MidiEvent(0, 3, MidiMessage.Channel(0xb0, 0, 0)),
                MidiEvent(0, 4, MidiMessage.Channel(0xb0, 32, 0)),
                MidiEvent(0, 5, MidiMessage.Channel(0xc0, 0)),
                MidiEvent(0, 6, MidiMessage.Meta(0x2f, emptyList()))
            ))))
        }
    }
}

internal fun midiText(s: String): List<Int> = s.toByteArray(Charsets.UTF_8).map { it.toInt() and 255 }

/** Exact fractional carry across tempo changes; no cumulative floating-point drift. */
private class TempoMap(ppq: Int, events: List<TempoEvent>) {
    private val divisionLong = ppq.toLong()
    private val division = BigInteger.valueOf(divisionLong)
    private data class Segment(val tick: Long, val numerator: BigInteger, val tempo: Int) {
        val numeratorLong = if (numerator.bitLength() <= 63) numerator.toLong() else -1L
    }
    private val segments = buildList {
        var s = Segment(0, BigInteger.ZERO, 500_000)
        add(s)
        for (e in events) {
            s = Segment(e.tick, s.numerator + BigInteger.valueOf(e.tick - s.tick) *
                BigInteger.valueOf(s.tempo.toLong()), e.microsecondsPerQuarter)
            if (last().tick == s.tick) removeAt(lastIndex)
            add(s)
        }
    }
    private fun indexAtTick(tick: Long): Int {
        require(tick >= 0)
        var lo = 0
        var hi = segments.lastIndex
        while (lo < hi) {
            val mid = lo + (hi - lo + 1) / 2
            if (segments[mid].tick <= tick) lo = mid else hi = mid - 1
        }
        return lo
    }
    fun tempoAt(tick: Long): Int = segments[indexAtTick(tick)].tempo
    fun microsAt(tick: Long): Long {
        val s = segments[indexAtTick(tick)]
        val delta = tick - s.tick
        if (s.numeratorLong >= 0 && delta <= (Long.MAX_VALUE - s.numeratorLong) / s.tempo) {
            return (s.numeratorLong + delta * s.tempo) / divisionLong
        }
        val result = (s.numerator + BigInteger.valueOf(delta) *
            BigInteger.valueOf(s.tempo.toLong())) / division
        return result.min(BigInteger.valueOf(Long.MAX_VALUE)).toLong()
    }
    fun tickAt(micros: Long): Long {
        require(micros >= 0)
        // Greatest tick with its (floor-rounded) microsecond timestamp <= micros.
        // Ordinary projects avoid BigInteger allocations at transport's frame cadence.
        if (micros < Long.MAX_VALUE / divisionLong) {
            val target = (micros + 1) * divisionLong - 1
            var lo = 0
            var hi = segments.lastIndex
            while (lo < hi) {
                val mid = lo + (hi - lo + 1) / 2
                val n = segments[mid].numeratorLong
                if (n >= 0 && n <= target) lo = mid else hi = mid - 1
            }
            val s = segments[lo]
            val delta = (target - s.numeratorLong) / s.tempo
            val next = segments.getOrNull(lo + 1)?.tick?.minus(1) ?: Long.MAX_VALUE
            return s.tick + minOf(delta, next - s.tick)
        }
        val target = (BigInteger.valueOf(micros) + BigInteger.ONE) * division - BigInteger.ONE
        var lo = 0
        var hi = segments.lastIndex
        while (lo < hi) {
            val mid = lo + (hi - lo + 1) / 2
            if (segments[mid].numerator <= target) lo = mid else hi = mid - 1
        }
        val s = segments[lo]
        val t = BigInteger.valueOf(s.tick) +
            (target - s.numerator) / BigInteger.valueOf(s.tempo.toLong())
        val next = segments.getOrNull(lo + 1)?.tick?.minus(1) ?: Long.MAX_VALUE
        return t.min(BigInteger.valueOf(next)).toLong()
    }
}
