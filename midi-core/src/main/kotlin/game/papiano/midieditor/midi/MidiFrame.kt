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
        require(tickA >= 0 && tickB >= 0 && keyA in 0..127 && keyB in 0..127)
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
class MidiClipboard private constructor(
    val originTick: Long,
    val originKey: Int,
    val maxKey: Int,
    internal val entries: List<Entry>
) {
    val minKey: Int get() = originKey
    val size: Int get() = entries.size
    val durationTicks:Long get() = entries.maxOfOrNull{it.endOffset} ?: 0L
    val isEmpty: Boolean get() = entries.isEmpty()
    /** The minimum/maximum destination row offsets including any cross-track release endpoint. */
    val minTrackOffset: Int get() = entries.minOfOrNull { minOf(it.onTrackOffset, it.offTrackOffset) } ?: 0
    val maxTrackOffset: Int get() = entries.maxOfOrNull { maxOf(it.onTrackOffset, it.offTrackOffset) } ?: 0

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

    companion object {
        fun empty(): MidiClipboard = MidiClipboard(0L, 0, 0, emptyList())

        fun capture(project: MidiProject, selectedIds: Set<Long>, timeline:Boolean=false): MidiClipboard {
            if (selectedIds.isEmpty()) return empty()
            val notes = selectedIds.map { id ->
                requireNotNull(project.noteIndex.byId(id)) { "Selection changed; select notes again" }
            }.flatMap{if(timeline)project.visibleParts(it)else listOf(it)}.sortedWith(compareBy<MidiNote> { it.startTick }.thenBy { it.onEventId })
            require(notes.isNotEmpty()){"No audible notes in the selected range"}
            val tracks = project.tracks.mapIndexed { index, track -> track.id to index }.toMap()
            val firstRow = notes.minOf { tracks.getValue(it.trackId) }
            val originTick = notes.minOf { it.startTick }
            val originKey = notes.minOf { it.key }
            val entries = notes.map { n ->
                val release = requireNotNull(project.eventById(n.offTrackId,n.offEventId)).message as MidiMessage.Channel
                Entry(n.startTick - originTick, n.endTick - originTick, n.key - originKey,
                    tracks.getValue(n.trackId) - firstRow, tracks.getValue(n.offTrackId) - firstRow,
                    n.channel, n.velocity, release.command, release.data2)
            }
            return MidiClipboard(originTick, originKey, notes.maxOf { it.key }, entries)
        }
    }
}
