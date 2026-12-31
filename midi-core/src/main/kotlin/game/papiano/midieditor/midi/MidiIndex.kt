package game.papiano.midieditor.midi

import java.util.PriorityQueue

/**
 * Immutable, model-revision-scoped interval index. Exact queries include notes that start before
 * the viewport and still intersect it, and never look at pixel coordinates or synth sustain tails.
 */
class MidiNoteIndex internal constructor(
    sourceNotes: List<MidiNote>?,
    trackNotesOverride: Map<Long,List<MidiNote>>? = null,
    trackBucketsOverride: Map<Long,List<Bucket>>? = null,
    deferredNotes: (() -> List<MidiNote>)? = null,
    private val lookupOverride: ((Long)->MidiNote?)? = null
) {
    // Most editor actions only touch one track. Merge the entire song only when an
    // all-track operation actually asks; track browsing and edit warmup use local tables.
    private val notes: List<MidiNote> by lazy { sourceNotes ?: requireNotNull(deferredNotes).invoke() }
    private val noteOrder = compareBy<MidiNote> { it.startTick }.thenBy { it.onEventId }
    private val byId by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { notes.associateBy { it.onEventId } }
    operator fun get(onEventId: Long): MidiNote? = byId(onEventId)
    fun byId(onEventId: Long): MidiNote? = if (lookupOverride != null) lookupOverride.invoke(onEventId) else byId[onEventId]
    val size: Int = sourceNotes?.size ?: requireNotNull(trackNotesOverride).values.sumOf { it.size }

    companion object {
        internal fun buildBuckets(source: List<MidiNote>): List<Bucket> = source.groupBy { it.key }
            .entries.sortedBy { it.key }.map { Bucket(it.key, it.value) }
    }
    private val trackNotes = trackNotesOverride ?: notes.groupBy { it.trackId }
    fun notesForTrack(trackId: Long): List<MidiNote> = trackNotes[trackId].orEmpty()
    private val tracks = trackBucketsOverride ?: trackNotes.mapValues { (_, v) -> buildBuckets(v) }
    private val all by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { buildBuckets(notes) }
    private fun pitches(trackId: Long?, lowKey: Int, highKey: Int): List<Bucket> =
        (if (trackId == null) all else tracks[trackId].orEmpty()).filter { it.key in lowKey..highKey }

    /** Binary search by onset only: velocity bars attach to starts, not sustained tails. */
    fun nearestOnset(trackId: Long, tick: Long, tolerance: Long): MidiNote? {
        require(tick >= -MAX_TICK && tolerance >= 0)
        val list = notesForTrack(trackId)
        var lo = 0; var hi = list.size
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (list[m].startTick < tick) lo = m + 1 else hi = m
        }
        val before = list.getOrNull(lo - 1)
        val after = list.getOrNull(lo)
        val best = if (before == null || (after != null && after.startTick - tick < tick - before.startTick)) after else before
        return best?.takeIf { kotlin.math.abs(it.startTick - tick) <= tolerance }
    }

    /** Highest onset/ID at the touched pitch without building all overlapping note objects. */
    fun hitNote(trackId: Long, startTick: Long, endTick: Long, key: Int): MidiNote? {
        checkRange(startTick, endTick, key, key)
        val buckets = tracks[trackId].orEmpty()
        val i = buckets.binarySearchBy(key) { it.key }
        return if (i < 0) null else buckets[i].lastHit(startTick, endTick)
    }

    /**
     * Exact half-open time query [startTick,endTick), inclusive pitch bounds. A zero-width
     * time range is a point query. Returned notes are sorted by onset and stable event ID.
     */
    fun query(trackId: Long?, startTick: Long, endTick: Long, lowKey: Int = 0, highKey: Int = 127): List<MidiNote> {
        checkRange(startTick, endTick, lowKey, highKey)
        return exactBuckets(pitches(trackId, lowKey, highKey), startTick, endTick)
    }

    private fun exactBuckets(buckets: List<Bucket>, startTick: Long, endTick: Long): List<MidiNote> {
        val lists = buckets.mapNotNull { b ->
            b.exact(startTick, endTick).takeIf { it.isNotEmpty() }
        }
        if (lists.size <= 1) return lists.firstOrNull().orEmpty()
        data class Cursor(val list: List<MidiNote>, var i: Int = 0)
        val queue = PriorityQueue<Cursor> { a, b -> noteOrder.compare(a.list[a.i], b.list[b.i]) }
        lists.forEach { queue.add(Cursor(it)) }
        val result = ArrayList<MidiNote>(lists.sumOf { it.size })
        while (queue.isNotEmpty()) {
            val c = queue.remove()
            result.add(c.list[c.i++])
            if (c.i < c.list.size) queue.add(c)
        }
        return result
    }

    /**
     * Bounded representative viewport sample for display ONLY. Uses indexed onset sampling and
     * interval-pruned carry-in notes, never materializes the full dense viewport. Selection,
     * hit-testing, copy, editing, and export must use the exact query.
     */
    fun preview(trackId: Long?, startTick: Long, endTick: Long, lowKey: Int = 0,
        highKey: Int = 127, maxItems: Int = 1024): List<MidiNote> {
        checkRange(startTick, endTick, lowKey, highKey)
        return sampleBuckets(pitches(trackId, lowKey, highKey), startTick, endTick, maxItems)
    }

    /** Piano-roll reference layer only. Exclude the editable physical row *before* allocating
     * the visible budget; a dense melody must never displace a sparse sibling on the same channel. */
    fun previewOtherTracks(activeTrackId: Long, startTick: Long, endTick: Long,
        lowKey: Int, highKey: Int, maxItems: Int): List<MidiNote> {
        checkRange(startTick, endTick, lowKey, highKey)
        val buckets = buildList {
            for ((id, byPitch) in tracks) if (id != activeTrackId)
                for (b in byPitch) if (b.key in lowKey..highKey) add(b)
        }
        return sampleBuckets(buckets, startTick, endTick, maxItems)
    }

    private fun sampleBuckets(buckets: List<Bucket>, startTick: Long, endTick: Long, maxItems: Int): List<MidiNote> {
        require(maxItems >= 0)
        if (maxItems == 0) return emptyList()
        val nonempty = buckets.mapNotNull { b ->
            val count = b.countAtMost(startTick, endTick, maxItems)
            if (count == 0) null else b to count
        }
        if (nonempty.isEmpty()) return emptyList()
        val total = nonempty.sumOf { it.second.toLong() }
        // If everything is visible within the render budget, don't hide any notes.
        if (total <= maxItems && nonempty.none { it.second == maxItems })
            return exactBuckets(nonempty.map { it.first }, startTick, endTick)
        val chosen = if (nonempty.size <= maxItems) nonempty else
            List(maxItems) { nonempty[(it.toLong() * nonempty.size / maxItems).toInt()] }
        val result = ArrayList<MidiNote>(minOf(maxItems, size))
        val quota = IntArray(chosen.size) { 1 }
        val remaining = maxItems - chosen.size
        val weight = chosen.sumOf { (it.second - 1).toLong() }
        if (remaining > 0 && weight > 0) {
            for (i in chosen.indices) quota[i] += (remaining.toLong() * (chosen[i].second - 1) / weight).toInt()
            var leftover = maxItems - quota.sum()
            for (i in chosen.indices) {
                if (leftover <= 0) break
                if (quota[i] < chosen[i].second) { quota[i]++; leftover-- }
            }
        }
        chosen.forEachIndexed { i, (b, _) -> result.addAll(b.sample(startTick, endTick, quota[i])) }
        return result.sortedWith(noteOrder)
    }

    private fun checkRange(start: Long, end: Long, low: Int, high: Int) {
        require(start >= -MAX_TICK && end >= start && low in 0..127 && high in low..127) { "Invalid MIDI viewport" }
    }

    /** Per-pitch sorted onsets and a max-release segment tree for long-note overlap. */
    internal class Bucket(val key: Int, private val values: List<MidiNote>) {
        private var leaf = 1
        init { while (leaf < values.size) leaf *= 2 }
        private val maxEnd = LongArray(leaf * 2) { -1L }.apply {
            values.forEachIndexed { i, n -> this[leaf + i] = n.endTick }
            for (i in leaf - 1 downTo 1) this[i] = maxOf(this[2 * i], this[2 * i + 1])
        }
        private val minEnd = LongArray(leaf * 2) { Long.MAX_VALUE }.apply {
            values.forEachIndexed { i, n -> this[leaf + i] = n.endTick }
            for (i in leaf - 1 downTo 1) this[i] = minOf(this[2 * i], this[2 * i + 1])
        }
        private fun countCrossing(node: Int, left: Int, right: Int, limit: Int, start: Long, cap: Int): Int {
            if (cap <= 0 || left >= limit || maxEnd[node] <= start) return 0
            if (right <= limit && minEnd[node] > start) return minOf(cap,right-left)
            if (right-left == 1) return 1
            val mid=(left+right)/2
            val a=countCrossing(node*2,left,mid,limit,start,cap)
            return a+countCrossing(node*2+1,mid,right,limit,start,cap-a)
        }
        fun countAtMost(start:Long,end:Long,cap:Int):Int {
            val first=lower(start,false)
            val visible=onsetEnd(start,end)-first
            if(visible>=cap)return cap
            return visible+countCrossing(1,0,leaf,first,start,cap-visible)
        }
        private fun lower(tick: Long, inclusive: Boolean): Int {
            var lo = 0
            var hi = values.size
            while (lo < hi) {
                val m = lo + (hi - lo) / 2
                val t = values[m].startTick
                if (t < tick || (inclusive && t == tick)) lo = m + 1 else hi = m
            }
            return lo
        }
        private fun appendCrossing(node: Int, left: Int, right: Int, limit: Int, start: Long,
            out: MutableList<MidiNote>, budget: Int) {
            if (left >= limit || out.size >= budget || maxEnd[node] <= start) return
            if (right - left == 1) {
                // Here onset < start and note-off strictly after start.
                out.add(values[left])
                return
            }
            val mid = (left + right) / 2
            appendCrossing(node * 2, left, mid, limit, start, out, budget)
            appendCrossing(node * 2 + 1, mid, right, limit, start, out, budget)
        }
        private fun crossing(start: Long, before: Int, budget: Int): List<MidiNote> {
            if (before == 0 || budget == 0) return emptyList()
            val out = ArrayList<MidiNote>()
            appendCrossing(1, 0, leaf, before, start, out, budget)
            return out
        }
        private fun onsetEnd(start: Long, end: Long) = lower(end, inclusive = start == end)
        fun exact(start: Long, end: Long): List<MidiNote> {
            val first = lower(start, inclusive = false)
            val last = onsetEnd(start, end)
            val prior = crossing(start, first, Int.MAX_VALUE)
            if (first == last) return prior
            if (prior.isEmpty()) return values.subList(first, last)
            return ArrayList<MidiNote>(prior.size + last - first).apply {
                addAll(prior); addAll(values.subList(first, last))
            }
        }
        fun lastHit(start: Long, end: Long): MidiNote? {
            val first = lower(start, inclusive = false)
            val last = onsetEnd(start, end)
            if (last > first) return values[last - 1]
            fun prior(node: Int, left: Int, right: Int): MidiNote? {
                if (left >= first || maxEnd[node] <= start) return null
                if (right - left == 1) return values[left]
                val mid = (left + right) ushr 1
                return prior(node * 2 + 1, mid, right) ?: prior(node * 2, left, mid)
            }
            return prior(1, 0, leaf)
        }
        fun has(start: Long, end: Long): Boolean {
            val first = lower(start, inclusive = false)
            if (onsetEnd(start, end) > first) return true
            return crossing(start, first, 1).isNotEmpty()
        }
        fun sample(start: Long, end: Long, budget: Int): List<MidiNote> {
            if (budget <= 0) return emptyList()
            val first = lower(start, inclusive = false)
            val last = onsetEnd(start, end)
            val onsetCount = last - first
            // Reserve bounded space for releases crossing the left edge. If no carry-in, use all
            // space for onsets; if few onsets, use spare space for carry-in.
            val carryBudget = if (onsetCount == 0) budget else if (budget == 1) 0
                else maxOf(1, budget / 4, budget - onsetCount)
            val prior = crossing(start, first, carryBudget)
            val n = minOf(onsetCount, budget - prior.size)
            val result = ArrayList<MidiNote>(prior.size + n)
            result.addAll(prior)
            if (n == onsetCount) result.addAll(values.subList(first, last))
            else if (n > 0) {
                for (index in stablePreviewOrdinals(first,last,n)) result.add(values[index])
            }
            return result
        }
    }
}

data class SustainSpan(val startTick: Long, val endTick: Long, val value: Int, val source: TrackEvent?) {
    val held: Boolean get() = value >= 64
}

/** Clipped continuous held block, with exact source boundaries (possibly outside viewport). */
data class SustainHold(
    val channel: Int, val startTick: Long, val endTick: Long,
    val startEvent: TrackEvent, val endEvent: TrackEvent?,
    val carryIn: Boolean, val openEnd: Boolean, val points: List<TrackEvent>
) {
    val actualStartTick: Long get() = startEvent.event.tick
    val actualEndTick: Long? get() = endEvent?.event?.tick
}

/** Source-ordered MIDI control/program/pressure lookup, shared by all tracks on a channel. */
class MidiControlIndex internal constructor(timeline: List<TrackEvent>) {
    private data class Item(val source: TrackEvent, val order: Int, val message: MidiMessage.Channel) {
        val tick: Long get() = source.event.tick
    }
    private val controls = Array(16) { arrayOfNulls<MutableList<Item>>(128) }
    private val programs = Array(16) { mutableListOf<Item>() }
    private val pitch = Array(16) { mutableListOf<Item>() }
    init {
        timeline.forEachIndexed { order, e ->
            val m = e.event.message as? MidiMessage.Channel ?: return@forEachIndexed
            when (m.command) {
                0xb0 -> {
                    val list = controls[m.channel][m.data1] ?: mutableListOf<Item>().also { controls[m.channel][m.data1] = it }
                    list.add(Item(e, order, m))
                }
                0xc0 -> programs[m.channel].add(Item(e, order, m))
                0xe0 -> pitch[m.channel].add(Item(e, order, m))
            }
        }
    }
    private fun bound(list: List<Item>, tick: Long, includeEqual: Boolean): Int {
        var lo = 0
        var hi = list.size
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            if (list[mid].tick < tick || (includeEqual && list[mid].tick == tick)) lo = mid + 1
            else hi = mid
        }
        return lo
    }
    fun hasController(channel:Int,controller:Int):Boolean = list(channel,controller).isNotEmpty()
    private fun list(channel: Int, controller: Int): List<Item> {
        require(channel in 0..15 && controller in 0..127)
        return controls[channel][controller].orEmpty()
    }
    private fun latest(list: List<Item>, tick: Long) = list.getOrNull(bound(list, tick, true) - 1)
    /** Nearest real controller point; ties prefer the later authored value/tick. */
    fun nearestController(channel:Int,controller:Int,tick:Long,tolerance:Long):TrackEvent? {
        require(tick>=0 && tolerance>=0)
        val points=list(channel,controller)
        val split=bound(points,tick,true)
        val left=points.getOrNull(split-1)
        val firstRight=points.getOrNull(split)
        val right=firstRight?.let{latest(points,it.tick)}
        val a=left?.let{tick-it.tick}?:Long.MAX_VALUE
        val b=right?.let{it.tick-tick}?:Long.MAX_VALUE
        val choice=if(a<b)left else right?:left
        return choice?.takeIf{minOf(a,b)<=tolerance}?.source
    }
    private fun persistent(controller: Int): Boolean = controller == 0 || controller == 7 || controller == 10 || controller == 32

    /**
     * Real source controller points in closed [startTick,endTick]. Optionally include the last
     * actual CC before the viewport (not a synthesized CC). Duplicates retain source order.
     */
    fun query(channel: Int, controller: Int, startTick: Long, endTick: Long,
        includePrevious: Boolean = false): List<TrackEvent> {
        require(startTick >= 0 && endTick >= startTick)
        val points = list(channel, controller)
        val first = bound(points, startTick, false)
        val last = bound(points, endTick, true)
        val begin = if (includePrevious && first > 0) first - 1 else first
        return points.subList(begin, last).map { it.source }
    }

    fun valueAt(channel: Int, controller: Int, tick: Long, defaultValue: Int = 0): Int {
        require(tick >= 0 && defaultValue in 0..127)
        val cc = latest(list(channel, controller), tick)
        val reset = latest(list(channel, 121), tick)
        if (cc == null || (!persistent(controller) && controller != 121 && reset != null && cc.order < reset.order))
            return defaultValue
        return cc.message.data2
    }

    /** Actual sounding 14-bit bank, not CC0/CC32 values pending for the next Program Change.
     * Source order is decisive where a bank select follows a program at the same tick. */
    fun soundingBankAt(channel:Int,tick:Long):Int {
        require(channel in 0..15 && tick>=0L)
        val program=latest(programs[channel],tick)?:return 0
        fun before(cc:Int):Int {
            val events=list(channel,cc)
            var lo=0;var hi=events.size
            while(lo<hi){val m=(lo+hi) ushr 1;if(events[m].order<program.order)lo=m+1 else hi=m}
            return events.getOrNull(lo-1)?.message?.data2?:0
        }
        return (before(0) shl 7) or before(32)
    }
    /** Channel-wide controller state, including current pending bank-select values. */
    fun stateAt(channel: Int, tick: Long): ChannelState {
        require(channel in 0..15 && tick >= 0)
        val reset = latest(list(channel, 121), tick)
        val values = HashMap<Int, Int>()
        controls[channel].forEachIndexed { cc, events ->
            if (cc == 121 || events == null) return@forEachIndexed
            val item = latest(events, tick) ?: return@forEachIndexed
            if (persistent(cc) || reset == null || item.order > reset.order) values[cc] = item.message.data2
        }
        val bend = latest(pitch[channel], tick)?.takeIf { reset == null || it.order > reset.order }?.message
        return ChannelState(channel,
            bankMsb = values[0] ?: 0, bankLsb = values[32] ?: 0,
            program = latest(programs[channel], tick)?.message?.data1 ?: 0,
            volume = values[7] ?: 100, pan = values[10] ?: 64, sustain = values[64] ?: 0,
            controls = values, pitchBend = bend?.let { it.data1 or (it.data2 shl 7) } ?: 8192)
    }

    private data class Hold(val start: Item, val end: Item?, val points: List<TrackEvent>)
    private val holds = Array(16) { channel -> lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val points = list(channel, 64)
        val resets = list(channel, 121)
        var p = 0
        var r = 0
        var start: Item? = null
        var members = ArrayList<TrackEvent>()
        val out = ArrayList<Hold>()
        while (p < points.size || r < resets.size) {
            val a = points.getOrNull(p)
            val b = resets.getOrNull(r)
            val e = if (a != null && (b == null || a.order < b.order)) a.also { p++ }
                else requireNotNull(b).also { r++ }
            if (e.message.data1 == 64 && e.message.data2 >= 64) {
                if (start == null) start = e
                members.add(e.source)
            } else if (start != null) {
                out.add(Hold(start, e, members))
                start = null
                members = ArrayList()
            }
        }
        if (start != null) out.add(Hold(start, null, members))
        out
    } }

    // Keep original event order across tracks, including a reset and a CC64 at the same tick.
    // Built once per immutable revision/channel on first use, never from a draw callback.
    private val pedalEvents = Array(16) { channel -> lazy {
        val pedal=list(channel,64); val resets=list(channel,121)
        val events=ArrayList<Item>(pedal.size+resets.size)
        var p=0; var r=0
        while(p<pedal.size || r<resets.size){
            if(r==resets.size || p<pedal.size && pedal[p].order<resets[r].order) events.add(pedal[p++])
            else events.add(resets[r++])
        }
        PedalSeries(events)
    } }
    private class PedalSeries(val events:List<Item>){
        val pedalTracks=events.asSequence().filter{it.message.data1==64}.map{it.source.trackId}.toSet()
        // Cache whole-block extrema. At very dense zoom, preserve impulses instead of probing
        // a single arbitrary tick in each screen column. All four representatives are real IDs.
        private fun value(i:Int)=events[i].message.let{if(it.data1==64)it.data2 else 0}
        private val bins=(events.size+63)/64
        private val minima=IntArray(bins); private val maxima=IntArray(bins)
        init{
            for(b in 0 until bins){
                val lo=b*64;var mn=lo;var mx=lo
                for(i in lo+1 until minOf(lo+64,events.size)){
                    if(value(i)<value(mn))mn=i
                    if(value(i)>value(mx))mx=i
                }
                minima[b]=mn;maxima[b]=mx
            }
        }
        fun append(first:Int,end:Int,out:MutableList<TrackEvent>){
            var mn=first;var mx=first;var i=first
            while(i<end){
                val block=i/64
                val whole=i%64==0 && end-i>=64
                val l=if(whole)minima[block] else i;val h=if(whole)maxima[block] else i
                if(value(l)<value(mn))mn=l
                if(value(h)>value(mx))mx=h
                i+=if(whole)64 else 1
            }
            var last=-1
            val ordered=intArrayOf(first,mn,mx,end-1);ordered.sort()
            for(ordinal in ordered)if(ordinal!=last){out.add(events[ordinal].source);last=ordinal}
        }
    }
    /** Exact when sparse; dense traces retain real extrema, boundaries, IDs and source order.
     * No fake editable events; callers retain exact indices for editing, export, and hits. */
    fun pedalPreviewEvents(channel:Int,start:Long,end:Long,budget:Int,
        allowCc64Track:((Long)->Boolean)?=null):List<TrackEvent>{
        require(channel in 0..15 && start>=0 && end>=start && budget>=16)
        val source=pedalEvents[channel].value
        // Removed takes must neither mask a valid point nor reappear as an editable handle.
        val series=if(allowCc64Track!=null && source.pedalTracks.any{!allowCc64Track(it)})
            PedalSeries(source.events.filter{it.message.data1==121 || allowCc64Track(it.source.trackId)}) else source
        val all=series.events
        val first=bound(all,start,false);val last=bound(all,end,true)
        if(last-first<=budget)return all.subList(first,last).map{it.source}
        val stride=previewStride(last-first,budget/4-1)
        val result=ArrayList<TrackEvent>(budget)
        var i=first
        while(i<last){
            val stop=minOf(last.toLong(),(i.toLong()/stride+1)*stride).toInt()
            series.append(i,stop,result);i=stop
        }
        return result
    }
    fun pedalPreviewTrace(channel:Int,start:Long,end:Long,budget:Int):List<Pair<Long,Int>> = buildList{
        add(start to valueAt(channel,64,start))
        for(event in pedalPreviewEvents(channel,start,end,budget)){
            val m=event.event.message as MidiMessage.Channel
            val tick=event.event.tick;val value=if(m.data1==64)m.data2 else 0
            if(tick==last().first)set(lastIndex,tick to value)
            else if(value!=last().second)add(tick to value)
        }
        if(last().first<end)add(end to valueAt(channel,64,end))
    }
    /** Indexed binary holds. Exact raw intermediate/half-pedal points remain separately available. */
    fun sustainHolds(channel: Int, startTick: Long, endTick: Long, limit: Int = Int.MAX_VALUE,
        stablePreview: Boolean = false): List<SustainHold> {
        require(limit >= 0)
        require(channel in 0..15 && startTick >= 0 && endTick >= startTick)
        if (startTick == endTick || limit == 0) return emptyList()
        val values = holds[channel].value
        var lo = 0
        var hi = values.size
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            val end = values[mid].end?.tick
            if (end != null && end <= startTick) lo = mid + 1 else hi = mid
        }
        val out = ArrayList<SustainHold>()
        val indices=if(stablePreview){
            var left=lo;var right=values.size
            while(left<right){val mid=(left+right) ushr 1
                if(values[mid].start.tick<endTick)left=mid+1 else right=mid}
            stablePreviewOrdinals(lo,left,limit)
        } else lo until values.size
        for (i in indices) {
            val h = values[i]
            if (h.start.tick >= endTick || out.size >= limit) break
            val end = h.end?.tick
            val left = maxOf(startTick, h.start.tick)
            val right = minOf(endTick, end ?: endTick)
            if (right > left) out.add(SustainHold(channel, left, right, h.start.source, h.end?.source,
                h.start.tick < startTick, end == null || end > endTick, h.points))
        }
        return out
    }

    /**
     * Exact clipped sustain intervals in [startTick,endTick). CC64 values 0..127 remain intact,
     * including half pedal. CC121 is a real reset edge. Same-tick transitions remain available
     * via query() even though zero-width spans cannot be drawn.
     */
    fun sustainSpans(channel: Int, startTick: Long, endTick: Long): List<SustainSpan> {
        require(startTick >= 0 && endTick >= startTick)
        if (startTick == endTick) return emptyList()
        val points = list(channel, 64)
        val resets = list(channel, 121)
        val prior = latest(points, startTick)
        val reset = latest(resets, startTick)
        var source = if (prior != null && (reset == null || prior.order > reset.order)) prior else reset
        var value = if (source?.message?.data1 == 64) source.message.data2 else 0
        var cursor = startTick
        var p = bound(points, startTick, true)
        var r = bound(resets, startTick, true)
        val out = ArrayList<SustainSpan>()
        while (true) {
            val point = points.getOrNull(p)
            val resetPoint = resets.getOrNull(r)
            val next = when {
                point == null -> resetPoint?.also { r++ }
                resetPoint == null || point.order < resetPoint.order -> point.also { p++ }
                else -> resetPoint.also { r++ }
            } ?: break
            if (next.tick >= endTick) break
            if (next.tick > cursor) out.add(SustainSpan(cursor, next.tick, value, source?.source))
            cursor = next.tick
            source = next
            value = if (next.message.data1 == 64) next.message.data2 else 0
        }
        if (cursor < endTick) out.add(SustainSpan(cursor, endTick, value, source?.source))
        return out
    }
}
