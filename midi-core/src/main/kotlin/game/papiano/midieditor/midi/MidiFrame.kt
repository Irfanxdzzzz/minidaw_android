package game.papiano.midieditor.midi

/** Selection is in MIDI ticks and pitch rows, never screen pixels or seconds. */
object MidiFrame {
    /**
     * Include every note whose actual sounding-note interval overlaps the rectangle's time range
     * and whose pitch row/track is inside it. Note ends are exclusive: touching an adjacent note's
     * edge alone does not select it. A zero-width frame is a point query; a zero-length imported
     * note is an onset point. Both drag directions are equivalent.
     */
    fun select(
        notes: Iterable<MidiNote>, tickA: Long, tickB: Long,
        keyA: Int = 0, keyB: Int = 127, trackIds: Set<Long>? = null
    ): Set<Long> {
        require(tickA >= -MAX_TICK && tickB >= -MAX_TICK && keyA in 0..127 && keyB in 0..127)
        val start = minOf(tickA, tickB)
        val end = maxOf(tickA, tickB)
        val lowKey = minOf(keyA, keyB)
        val highKey = maxOf(keyA, keyB)
        val selected = LinkedHashSet<Long>()
        for (n in notes) {
            if (n.key !in lowKey..highKey || (trackIds != null && n.trackId !in trackIds)) continue
            val overlaps = when {
                n.startTick == n.endTick -> n.startTick >= start &&
                    (if (start == end) n.startTick == start else n.startTick < end)
                start == end -> n.startTick <= start && n.endTick > start
                else -> n.startTick < end && n.endTick > start
            }
            if (overlaps) selected.add(n.onEventId)
        }
        return selected
    }

    /** Signed relative quantization: an off-grid anchor cannot jump opposite the gesture. */
    fun snapDelta(delta:Long, grid:Long):Long {
        require(grid >= 0)
        if (grid == 0L || delta == 0L) return delta
        val rem = delta % grid
        val base = delta - rem
        val magnitude = kotlin.math.abs(rem)
        return if (magnitude < grid - magnitude) base
            else Math.addExact(base, if (delta < 0L) -grid else grid)
    }

    /** Nearest tick grid, halfway ties forward. Integer arithmetic avoids rounding drift. */
    fun snapTick(tick: Long, grid: Long): Long {
        require(tick >= 0 && grid > 0) { "Enable a positive snap grid" }
        val remainder = tick % grid
        val lower = tick - remainder
        if (remainder < grid - remainder) return lower
        return checkedAdd(lower, grid)
    }
}

internal fun checkedAdd(a: Long, b: Long): Long {
    require(a >= 0 && b >= 0 && a <= Long.MAX_VALUE - b) { "MIDI tick outside supported range" }
    return a + b
}

/**
 * Detached frame clipboard. Its origin is the earliest selected onset, lowest pitch, and
 * earliest selected note-on row; offsets survive source edits/deletion and zoom changes.
 * Notes can share one MIDI channel on several rows. Note-off encodings and cross-row endpoints
 * are retained. Global tempo, controls (including sustain), and metadata are deliberately not
 * copied as part of a note rectangle, so channel-wide automation does not get silently changed.
 */
data class MidiSelectionBounds(val tickA:Long,val tickB:Long,val keyA:Int?=null,val keyB:Int?=null,
    val firstTrackId:Long?=null,val lastTrackId:Long?=null) {
    init { require(tickA>=-MAX_TICK && tickB>=-MAX_TICK && listOfNotNull(keyA,keyB).all{it in 0..127}) }
}

class MidiClipboard private constructor(
    val originTrackId: Long,
    val originTick: Long,
    val originKey: Int,
    val maxKey: Int,
    internal val entries: List<Entry>,
    val bounds:MidiSelectionBounds?=null,
    private val outerLastRowOffset:Int=0
) {
    val minKey: Int get() = originKey
    val size: Int get() = entries.size
    val durationTicks:Long = maxOf(entries.maxOfOrNull{it.endOffset} ?: 0L,
        bounds?.let{maxOf(it.tickA,it.tickB)-originTick}?:0L)
    val isEmpty: Boolean get() = entries.isEmpty()
    /** The minimum/maximum destination row offsets including any cross-track release endpoint. */
    val minTrackOffset: Int = entries.minOfOrNull { minOf(it.onTrackOffset, it.offTrackOffset) } ?: 0
    val maxTrackOffset: Int = maxOf(outerLastRowOffset,entries.maxOfOrNull { maxOf(it.onTrackOffset, it.offTrackOffset) } ?: 0)

    data class PreviewNote(val startOffset:Long,val endOffset:Long,val pitchOffset:Int,val onTrackOffset:Int)
    /** Representative samples only; the full detached selection is always pasted. */
    fun previewNotes(limit:Int):List<PreviewNote> {
        require(limit >= 0)
        val n=minOf(entries.size,limit)
        return List(n){i ->
            val e=entries[if(n==1)0 else (i.toLong()*(entries.size-1)/(n-1)).toInt()]
            PreviewNote(e.startOffset,e.endOffset,e.pitchOffset,e.onTrackOffset)
        }
    }

    internal data class Entry(
        val startOffset: Long,
        val endOffset: Long,
        val pitchOffset: Int,
        val onTrackOffset: Int,
        val offTrackOffset: Int,
        val channel: Int,
        val velocity: Int,
        val offCommand: Int,
        val releaseVelocity: Int
    )

    /** A whole clip routes both endpoints to one destination SMF track.
     * Note selections keep their existing independent raw-row offset semantics. */
    internal fun forClipDestination(channel:Int?):MidiClipboard =
        MidiClipboard(originTrackId,originTick,originKey,maxKey,entries.map{
            it.copy(onTrackOffset=0,offTrackOffset=0,channel=channel?:it.channel)
        },bounds)

    companion object {
        fun empty(): MidiClipboard = MidiClipboard(-1L, 0L, 0, 0, emptyList())

        fun capture(project: MidiProject, selectedIds: Set<Long>, timeline:Boolean=false, bounds:MidiSelectionBounds?=null): MidiClipboard {
            if (selectedIds.isEmpty()) return empty()
            val left=bounds?.let{minOf(it.tickA,it.tickB)}?:0L
            val right=bounds?.let{maxOf(it.tickA,it.tickB)}?:Long.MAX_VALUE
            val keys=listOfNotNull(bounds?.keyA,bounds?.keyB)
            val rowBounds=listOfNotNull(bounds?.firstTrackId,bounds?.lastTrackId)
                .map{id->project.tracks.indexOfFirst{it.id==id}.also{require(it>=0){"Selected track no longer exists"}}}
            val eligibleRows=if(rowBounds.isEmpty())null else project.tracks
                .subList(rowBounds.min(),rowBounds.max()+1).mapTo(HashSet()){it.id}
            val notes=selectedIds.asSequence().map{id->
                requireNotNull(project.noteIndex.byId(id)){"Selection changed; select notes again"}
            }.flatMap{if(timeline)project.visibleParts(it).asSequence() else sequenceOf(it)}
                .filter{n->bounds==null || ((keys.isEmpty() || n.key in keys.min()..keys.max()) &&
                    (eligibleRows==null || n.trackId in eligibleRows) && when {
                        n.startTick==n.endTick -> n.startTick>=left && (if(left==right)n.startTick==left else n.startTick<right)
                        left==right -> n.startTick<=left && n.endTick>left
                        else -> n.startTick<right && n.endTick>left
                    })}
                .sortedWith(compareBy<MidiNote>{it.startTick}.thenBy{it.onEventId}).toList()
            require(notes.isNotEmpty()){"No audible notes in the selected range"}
            return fromNotes(project,notes,bounds)
        }

        internal fun fromNotes(project:MidiProject,notes:List<MidiNote>,bounds:MidiSelectionBounds?=null):MidiClipboard {
            if(notes.isEmpty())return empty()
            val tracks = project.tracks.mapIndexed { index, track -> track.id to index }.toMap()
            val selectedRows=listOfNotNull(bounds?.firstTrackId,bounds?.lastTrackId).map{id->
                requireNotNull(tracks[id]){"Selected track no longer exists"}
            }
            val firstRow = minOf(notes.minOf { tracks.getValue(it.trackId) },selectedRows.minOrNull()?:Int.MAX_VALUE)
            val originTick = minOf(notes.minOf{it.startTick},bounds?.let{minOf(it.tickA,it.tickB)}?:Long.MAX_VALUE)
            val selectedKeys=listOfNotNull(bounds?.keyA,bounds?.keyB)
            val originKey=minOf(notes.minOf{it.key},selectedKeys.minOrNull()?:127)
            val entries = notes.map { n ->
                val release = requireNotNull(project.eventById(n.offTrackId,n.offEventId)).message as MidiMessage.Channel
                Entry(n.startTick - originTick, n.endTick - originTick, n.key - originKey,
                    tracks.getValue(n.trackId) - firstRow, tracks.getValue(n.offTrackId) - firstRow,
                    n.channel, n.velocity, release.command, release.data2)
            }
            return MidiClipboard(project.tracks[firstRow].id, originTick, originKey, maxOf(notes.maxOf { it.key },selectedKeys.maxOrNull()?:0), entries,bounds,
                (selectedRows.maxOrNull()?:firstRow)-firstRow)
        }
    }
}
