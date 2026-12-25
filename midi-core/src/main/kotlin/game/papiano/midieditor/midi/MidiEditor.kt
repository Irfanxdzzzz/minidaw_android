package game.papiano.midieditor.midi

import kotlin.math.roundToInt

/**
 * Local project editing. Each gesture commits one immutable snapshot, so undo/redo is atomic.
 * Keep a single editor on the UI thread; consumers can safely read committed snapshots.
 */
class MidiEditor(initial: MidiProject, private val historyLimit: Int = 64) {
    init { require(historyLimit > 0) }
    var project: MidiProject = initial
        private set
    private val past = ArrayDeque<MidiProject>()
    private val future = ArrayDeque<MidiProject>()
    private var nextEventId = initial.tracks.flatMap { it.events }.maxOfOrNull { it.id }?.let(::nextId) ?: 0L
    private var nextTrackId = nextId(initial.tracks.maxOf { it.id })
    val canUndo: Boolean get() = past.isNotEmpty()
    val canRedo: Boolean get() = future.isNotEmpty()

    private fun nextId(id: Long): Long {
        require(id < Long.MAX_VALUE) { "MIDI editor ID limit reached" }
        return id + 1
    }
    private fun eventId(): Long = nextEventId.also { nextEventId = nextId(it) }
    private fun trackId(): Long = nextTrackId.also { nextTrackId = nextId(it) }
    private fun track(id: Long): MidiTrack = project.tracks.firstOrNull { it.id == id }
        ?: throw IllegalArgumentException("Unknown MIDI track")

    fun transact(transform: (MidiProject) -> MidiProject) {
        val previous = project
        val next = transform(previous)
        if (next == previous) return
        // Honor fresh IDs supplied by explicit public transactions; never reuse an ID after undo.
        val maxEvent = next.tracks.maxOf { t -> t.events.maxOfOrNull { it.id } ?: -1 }
        if (maxEvent >= nextEventId) nextEventId = nextId(maxEvent)
        val maxTrack = next.tracks.maxOf { it.id }
        if (maxTrack >= nextTrackId) nextTrackId = nextId(maxTrack)
        past.addLast(previous)
        val maxHistoryEventSlots = 2_000_000L
        var slots = past.sumOf { p -> p.tracks.sumOf { it.events.size.toLong() } }
        while (past.size > 1 && (past.size > historyLimit || slots > maxHistoryEventSlots)) {
            slots -= past.removeFirst().tracks.sumOf { it.events.size.toLong() }
        }
        future.clear()
        project = next
    }
    fun undo(): Boolean {
        if (!canUndo) return false
        future.addLast(project)
        project = past.removeLast()
        return true
    }
    fun redo(): Boolean {
        if (!canRedo) return false
        past.addLast(project)
        project = future.removeLast()
        return true
    }
    fun renameProject(name: String) {
        require(name.isNotBlank())
        transact { it.copy(name = name) }
    }

    private fun replaceTrack(t: MidiTrack) = transact { p ->
        p.copy(tracks = p.tracks.map { if (it.id == t.id) t else it })
    }
    private fun channelEvent(tick: Long, command: Int, channel: Int, d1: Int, d2: Int = 0): MidiEvent {
        require(channel in 0..15)
        return MidiEvent(tick, eventId(), MidiMessage.Channel(command or channel, d1, d2))
    }
    private fun checkNote(channel: Int, key: Int, startTick: Long, endTick: Long, velocity: Int) {
        require(channel in 0..15 && key in 0..127 && velocity in 1..127)
        require(startTick >= 0 && endTick >= startTick)
    }
    private fun noteEvents(channel: Int, key: Int, startTick: Long, endTick: Long, velocity: Int): List<MidiEvent> {
        checkNote(channel, key, startTick, endTick, velocity)
        return listOf(channelEvent(startTick, 0x90, channel, key, velocity),
            channelEvent(endTick, 0x80, channel, key))
    }

    /** Insert a note; never alters CC64 to simulate its length. */
    fun insertNote(trackId: Long, channel: Int, key: Int, startTick: Long, endTick: Long, velocity: Int): MidiNote {
        require(endTick > startTick) { "New notes need nonzero duration" }
        val t = track(trackId)
        val pair = noteEvents(channel, key, startTick, endTick, velocity)
        val result = MidiNote(trackId, pair[0].id, pair[1].id, channel, key, startTick, endTick, velocity)
        replaceTrack(t.copy(events = mergeNewNotes(t.events, pair)))
        return result
    }

    /** Validate stale/foreign selections before touching the project. */
    private fun currentNotes(selection: List<MidiNote>): List<MidiNote> {
        val current = project.notes().associateBy { it.onEventId }
        return selection.distinctBy { it.onEventId }.map { note ->
            require(current[note.onEventId] == note) { "MIDI note changed; reselect it before editing" }
            note
        }
    }

    fun updateNote(note: MidiNote, startTick: Long = note.startTick, endTick: Long = note.endTick,
        key: Int = note.key, velocity: Int = note.velocity, channel: Int = note.channel) {
        editNotes(listOf(note)) { it.copy(startTick = startTick, endTick = endTick,
            key = key, velocity = velocity, channel = channel) }
    }
    fun editNotes(notes: List<MidiNote>, transform: (MidiNote) -> MidiNote) =
        editNotesInternal(notes, verifyPairs = false, transform)

    private fun editNotesInternal(notes: List<MidiNote>, verifyPairs: Boolean, transform: (MidiNote) -> MidiNote) {
        val selection = currentNotes(notes)
        if (selection.isEmpty()) return
        val events = project.tracks.flatMap { it.events }.associateBy { it.id }
        val replacements = HashMap<Long, MidiEvent>()
        val intended = HashMap<Long, MidiNote>()
        for (old in selection) {
            val n = transform(old)
            require(n.trackId == old.trackId && n.offTrackId == old.offTrackId &&
                n.onEventId == old.onEventId && n.offEventId == old.offEventId) {
                "Use copy or a dedicated track action to move notes across tracks"
            }
            checkNote(n.channel, n.key, n.startTick, n.endTick, n.velocity)
            if (n == old) continue
            intended[n.onEventId] = n
            val originalOff = events.getValue(old.offEventId).message as MidiMessage.Channel
            replacements[n.onEventId] = MidiEvent(n.startTick, n.onEventId,
                MidiMessage.Channel(0x90 or n.channel, n.key, n.velocity))
            replacements[n.offEventId] = MidiEvent(n.endTick, n.offEventId,
                MidiMessage.Channel(originalOff.command or n.channel, n.key, originalOff.data2))
        }
        if (replacements.isEmpty()) return
        transact { p ->
            val candidate = p.copy(tracks = p.tracks.map { t ->
                val changed = t.events.filter { it.id in replacements }
                if (changed.isEmpty()) t else {
                    // Retain exact source ordering for velocity-only changes or same-tick edits.
                    val stationary = t.events.mapNotNull { e ->
                        val r = replacements[e.id] ?: return@mapNotNull e
                        if (r.tick == e.tick) r else null
                    }
                    val moved = changed.mapNotNull { e -> replacements[e.id]?.takeIf { it.tick != e.tick } }
                    t.copy(events = mergeNewNotes(stationary, moved))
                }
            })
            if (verifyPairs) verifyNotePairs(candidate, p.notes().map { intended[it.onEventId] ?: it })
            candidate
        }
    }

    private fun selectedNotes(selectedIds: Set<Long>): List<MidiNote> {
        val notes = project.notes().filter { it.onEventId in selectedIds }
        require(notes.size == selectedIds.size) { "Selection changed; select notes again" }
        return notes
    }

    /** Quantize selected note onsets only; durations, channels, release encoding and CC stay intact. */
    fun snapFrame(selectedIds: Set<Long>, grid: Long): List<MidiNote> {
        require(grid > 0) { "Enable a positive snap grid" }
        val notes = selectedNotes(selectedIds)
        editNotesInternal(notes, verifyPairs = true) { old ->
            val start = MidiFrame.snapTick(old.startTick, grid)
            old.copy(startTick = start, endTick = checkedAdd(start, old.endTick - old.startTick))
        }
        return selectedNotes(selectedIds)
    }

    /** Delete complete note pairs in one transaction, including genuine cross-track endpoints. */
    fun deleteFrame(selectedIds: Set<Long>) = deleteNotes(selectedNotes(selectedIds))

    private fun verifyNotePairs(candidate: MidiProject, expected: List<MidiNote>) {
        val actual = candidate.notes().associateBy { it.onEventId }
        require(actual.size == expected.size && expected.all { actual[it.onEventId] == it }) {
            "This edit would create ambiguous same-pitch MIDI note pairing; choose another position"
        }
    }

    fun deleteNote(note: MidiNote) = deleteNotes(listOf(note))
    fun deleteNotes(notes: List<MidiNote>) {
        val ids = currentNotes(notes).flatMap { listOf(it.onEventId, it.offEventId) }.toSet()
        if (ids.isEmpty()) return
        transact { p -> p.copy(tracks = p.tracks.map { t ->
            if (t.events.none { it.id in ids }) t else t.copy(events = t.events.filterNot { it.id in ids })
        }) }
    }
    fun deleteEvents(trackId: Long, ids: Set<Long>) {
        val t = track(trackId)
        require(ids.all { id -> t.events.any { it.id == id } }) { "Event is no longer in this track" }
        require(t.events.none { it.id in ids && (it.message as? MidiMessage.Meta)?.type == 0x2f }) {
            "End of Track is structural"
        }
        replaceTrack(t.copy(events = t.events.filterNot { it.id in ids }))
    }
    fun copyNotes(notes: List<MidiNote>, targetTrackId: Long, offsetTicks: Long,
        keyOffset: Int = 0, targetChannel: Int? = null): List<MidiNote> {
        return pasteNotes(currentNotes(notes), targetTrackId, offsetTicks, keyOffset, targetChannel)
    }
    /** Paste detached note snapshots, even after the source notes were edited or deleted. */
    fun pasteNotes(notes: List<MidiNote>, targetTrackId: Long, offsetTicks: Long,
        keyOffset: Int = 0, targetChannel: Int? = null): List<MidiNote> {
        val t = track(targetTrackId)
        val source = notes.distinctBy { it.onEventId }.sortedWith(compareBy<MidiNote> { it.startTick }.thenBy { it.onEventId })
        if (source.isEmpty()) return emptyList()
        val newEvents = ArrayList<MidiEvent>(source.size * 2)
        val copies = source.map { n ->
            val start = Math.addExact(n.startTick, offsetTicks)
            val end = Math.addExact(n.endTick, offsetTicks)
            val channel = targetChannel ?: n.channel
            val key = Math.addExact(n.key, keyOffset)
            val pair = noteEvents(channel, key, start, end, n.velocity)
            newEvents.addAll(pair)
            MidiNote(targetTrackId, pair[0].id, pair[1].id, channel, key, start, end, n.velocity)
        }
        replaceTrack(t.copy(events = mergeNewNotes(t.events, newEvents)))
        return copies
    }

    /**
     * Paste a detached frame into matching destination rows as one undo step. The earliest
     * selected note is anchored to targetTick; targetKey, if given, anchors the lowest pitch.
     * Track row spacing and source MIDI channels are preserved, including cross-track note-offs.
     * Invalid rows/ranges or ambiguous note pairing fail before the project is committed.
     */
    fun pasteFrame(clipboard: MidiClipboard, targetTrackId: Long, targetTick: Long,
        targetKey: Int? = null): List<MidiNote> {
        require(targetTick >= 0) { "Invalid paste tick" }
        val row = project.tracks.indexOfFirst { it.id == targetTrackId }
        require(row >= 0) { "Unknown paste track" }
        if (clipboard.isEmpty) return emptyList()
        val key = targetKey ?: clipboard.originKey
        require(key in 0..127 && key + (clipboard.maxKey - clipboard.originKey) <= 127) {
            "Copied pitches do not fit at this destination"
        }
        require(row + clipboard.minTrackOffset >= 0 && row + clipboard.maxTrackOffset < project.tracks.size) {
            "Copied track rows do not fit at this destination"
        }
        // Validate all ticks before allocating any note events.
        clipboard.entries.forEach { checkedAdd(targetTick, it.endOffset) }
        val existingCount = project.tracks.sumOf { it.events.size.toLong() }
        require(existingCount + clipboard.size.toLong() * 2 <= MidiCodec.MAX_EVENTS) {
            "Copied notes exceed the MIDI event limit"
        }
        val additions = HashMap<Long, MutableList<MidiEvent>>()
        val copies = clipboard.entries.map { e ->
            val start = checkedAdd(targetTick, e.startOffset)
            val end = checkedAdd(targetTick, e.endOffset)
            val pitch = key + e.pitchOffset
            val onTrack = project.tracks[row + e.onTrackOffset].id
            val offTrack = project.tracks[row + e.offTrackOffset].id
            val on = channelEvent(start, 0x90, e.channel, pitch, e.velocity)
            val off = channelEvent(end, e.offCommand, e.channel, pitch, e.releaseVelocity)
            additions.getOrPut(onTrack) { mutableListOf() }.add(on)
            additions.getOrPut(offTrack) { mutableListOf() }.add(off)
            MidiNote(onTrack, on.id, off.id, e.channel, pitch, start, end, e.velocity, offTrack)
        }
        transact { p ->
            val candidate = p.copy(tracks = p.tracks.map { t ->
                val events = additions[t.id]
                if (events == null) t else t.copy(events = mergeNewNotes(t.events, events))
            })
            verifyNotePairs(candidate, p.notes() + copies)
            candidate
        }
        return copies
    }

    /**
     * Keep untouched same-tick event order. At a new nonzero-length note-off boundary place off
     * before an existing same-key note-on; a new note-on stays after prior offs. Zero-length
     * imported/copied notes keep their own on->off order.
     */
    private fun mergeNewNotes(existing: List<MidiEvent>, additions: List<MidiEvent>): List<MidiEvent> {
        if (additions.isEmpty()) return existing
        val oldGroups = existing.groupBy { it.tick }
        val newGroups = additions.groupBy { it.tick }
        val result = ArrayList<MidiEvent>(existing.size + additions.size)
        val ticks = (oldGroups.keys + newGroups.keys).sorted()
        for (tick in ticks) {
            val old = oldGroups[tick].orEmpty().toMutableList()
            val incoming = newGroups[tick].orEmpty()
            val freshOns = mutableSetOf<Int>()
            for (e in incoming) {
                val m = e.message as? MidiMessage.Channel
                if (m == null) { old.add(e); continue }
                val key = m.channel * 128 + m.data1
                if (m.isNoteOff && key !in freshOns) {
                    val index = old.indexOfFirst { prior ->
                        val q = prior.message as? MidiMessage.Channel
                        q != null && q.isNoteOn && q.channel == m.channel && q.data1 == m.data1
                    }
                    if (index >= 0) old.add(index, e) else old.add(e)
                } else {
                    old.add(e)
                    if (m.isNoteOn) freshOns.add(key)
                }
            }
            result.addAll(old)
        }
        return result
    }

    fun setControl(trackId: Long, channel: Int, tick: Long, controller: Int, value: Int) {
        require(channel in 0..15 && tick >= 0 && controller in 0..127 && value in 0..127)
        val t = track(trackId)
        val target = t.events.indexOfLast { e ->
            val m = e.message as? MidiMessage.Channel
            e.tick == tick && m != null && m.command == 0xb0 && m.channel == channel && m.data1 == controller
        }
        val msg = MidiMessage.Channel(0xb0 or channel, controller, value)
        val events = t.events.toMutableList()
        if (target >= 0) {
            events[target] = events[target].copy(message = msg)
        } else {
            val i = events.indexOfFirst { e ->
                val m = e.message as? MidiMessage.Channel
                e.tick == tick && m != null && m.channel == channel && (m.isNoteOn || m.isNoteOff)
            }
            val event = MidiEvent(tick, eventId(), msg)
            if (i >= 0) events.add(i, event) else events.add(event)
        }
        replaceTrack(t.copy(events = events))
    }

    /**
     * Bank select MSB, LSB, then Program Change on the specified MIDI channel in this track.
     * Channel-wide, not per-track. Same-channel tracks will use the same active instrument.
     */
    fun setProgram(trackId: Long, channel: Int, tick: Long, program: Int, bankMsb: Int = 0, bankLsb: Int = 0) {
        require(channel in 0..15 && tick >= 0 && program in 0..127 && bankMsb in 0..127 && bankLsb in 0..127)
        val t = track(trackId)
        val existing = t.events.filterNot { e ->
            val m = e.message as? MidiMessage.Channel
            e.tick == tick && m != null && m.channel == channel &&
                (m.command == 0xc0 || (m.command == 0xb0 && m.data1 in listOf(0, 32)))
        }.toMutableList()
        val i = existing.indexOfFirst { e ->
            val m = e.message as? MidiMessage.Channel
            e.tick == tick && m != null && m.channel == channel
        }.let { if (it < 0) existing.size else it }
        existing.addAll(i, listOf(
            channelEvent(tick, 0xb0, channel, 0, bankMsb),
            channelEvent(tick, 0xb0, channel, 32, bankLsb),
            channelEvent(tick, 0xc0, channel, program)
        ))
        replaceTrack(t.copy(events = existing))
    }
    /**
     * Replace this controller at exactly the chosen tick throughout the shared MIDI channel.
     * Write before the first existing channel event at that tick (including a first-track note).
     * Other controllers and all events at other ticks remain untouched.
     */
    fun setChannelControl(trackId: Long, channel: Int, tick: Long, controller: Int, value: Int) {
        track(trackId)
        require(channel in 0..15 && tick >= 0 && controller in 0..127 && value in 0..127)
        replaceChannelAtTick(trackId, channel, tick,
            { it.command == 0xb0 && it.data1 == controller },
            listOf(channelEvent(tick, 0xb0, channel, controller, value)))
    }
    /** Explicitly edit the shared instrument for all tracks on this channel at this tick. */
    fun setChannelProgram(trackId: Long, channel: Int, tick: Long, program: Int,
        bankMsb: Int = 0, bankLsb: Int = 0) {
        track(trackId)
        require(channel in 0..15 && tick >= 0 && program in 0..127 && bankMsb in 0..127 && bankLsb in 0..127)
        replaceChannelAtTick(trackId, channel, tick,
            { it.command == 0xc0 || (it.command == 0xb0 && it.data1 in listOf(0, 32)) },
            listOf(channelEvent(tick, 0xb0, channel, 0, bankMsb),
                channelEvent(tick, 0xb0, channel, 32, bankLsb),
                channelEvent(tick, 0xc0, channel, program)))
    }
    private fun replaceChannelAtTick(trackId: Long, channel: Int, tick: Long,
        remove: (MidiMessage.Channel) -> Boolean, incoming: List<MidiEvent>) {
        val placement = project.tracks.first { t ->
            t.id == trackId || t.events.any { e ->
                e.tick == tick && (e.message as? MidiMessage.Channel)?.channel == channel
            }
        }.id
        transact { p -> p.copy(tracks = p.tracks.map { t ->
            val events = t.events.filterNot { e ->
                val m = e.message as? MidiMessage.Channel
                e.tick == tick && m != null && m.channel == channel && remove(m)
            }
            if (t.id != placement) {
                if (events.size == t.events.size) t else t.copy(events = events)
            } else {
                val list = events.toMutableList()
                val i = list.indexOfFirst { e ->
                    e.tick == tick && (e.message as? MidiMessage.Channel)?.channel == channel
                }.let { if (it < 0) list.size else it }
                list.addAll(i, incoming)
                t.copy(events = list)
            }
        }) }
    }
    fun setTempo(trackId: Long, tick: Long, bpm: Double) {
        require(tick >= 0 && bpm.isFinite() && bpm > 0)
        val us = (60_000_000.0 / bpm).roundToInt()
        require(us in 1..0xffffff) { "Tempo is outside the MIDI range" }
        setMeta(trackId, tick, 0x51, listOf((us ushr 16) and 255, (us ushr 8) and 255, us and 255))
    }
    fun setTimeSignature(trackId: Long, tick: Long, numerator: Int, denominatorExponent: Int,
        clocksPerClick: Int = 24, thirtySecondsPerQuarter: Int = 8) {
        require(numerator in 1..255 && denominatorExponent in 0..7 &&
            clocksPerClick in 1..255 && thirtySecondsPerQuarter in 1..255)
        setMeta(trackId, tick, 0x58, listOf(numerator, denominatorExponent, clocksPerClick, thirtySecondsPerQuarter))
    }
    private fun setMeta(trackId: Long, tick: Long, type: Int, data: List<Int>) {
        require(tick >= 0)
        track(trackId)
        val first = project.tracks.first()
        val existing = first.events.lastOrNull { it.tick == tick && (it.message as? MidiMessage.Meta)?.type == type }
        val event = MidiEvent(tick, existing?.id ?: eventId(), MidiMessage.Meta(type, data))
        // Project BPM/signature is global. Replace only duplicate events at this exact tick;
        // older/later imported tempo changes remain intact.
        transact { p -> p.copy(tracks = p.tracks.map { t ->
            val list = t.events.filterNot { it.tick == tick && (it.message as? MidiMessage.Meta)?.type == type }
                .toMutableList()
            if (t.id == first.id) {
                val i = list.indexOfFirst {
                    it.tick == tick && (it.message is MidiMessage.Channel || (it.message as? MidiMessage.Meta)?.type == 0x2f)
                }.let { if (it < 0) list.size else it }
                list.add(i, event)
                t.copy(events = list)
            } else if (list.size == t.events.size) t else t.copy(events = list)
        }) }
    }

    fun addTrack(name: String, channel: Int, program: Int = project.channelStateAt(0)[channel].program): Long {
        require(name.isNotBlank() && channel in 0..15 && program in 0..127)
        require(project.tracks.size < MidiCodec.MAX_TRACKS) { "Track limit reached" }
        val used = project.timeline().any { (it.event.message as? MidiMessage.Channel)?.channel == channel }
        require(!used || project.channelStateAt(0)[channel].program == program) {
            "Channel is shared; change its instrument explicitly or choose an unused channel"
        }
        val id = trackId()
        val events = mutableListOf(
            MidiEvent(0, eventId(), MidiMessage.Meta(0x03, midiText(name))),
            MidiEvent(0, eventId(), MidiMessage.Meta(0x20, listOf(channel)))
        )
        if (!used) events.addAll(listOf(channelEvent(0, 0xb0, channel, 0, 0),
            channelEvent(0, 0xb0, channel, 32, 0), channelEvent(0, 0xc0, channel, program)))
        events.add(MidiEvent(0, eventId(), MidiMessage.Meta(0x2f, emptyList())))
        transact { it.copy(tracks = it.tracks + MidiTrack(id, name, events)) }
        return id
    }
    fun renameTrack(trackId: Long, name: String) {
        require(name.isNotBlank())
        val t = track(trackId)
        val events = t.events.toMutableList()
        val i = events.indexOfFirst { (it.message as? MidiMessage.Meta)?.type == 0x03 }
        val m = MidiMessage.Meta(0x03, midiText(name))
        if (i >= 0) events[i] = events[i].copy(message = m)
        else events.add(0, MidiEvent(0, eventId(), m))
        replaceTrack(t.copy(name = name, events = events))
    }
    fun deleteTrack(trackId: Long) {
        track(trackId)
        require(project.tracks.size > 1) { "Keep at least one track" }
        val crossing = project.notes().any {
            (it.trackId == trackId && it.offTrackId != trackId) ||
                (it.trackId != trackId && it.offTrackId == trackId)
        }
        require(!crossing) { "Track contains cross-track note endpoints; delete those note pairs first" }
        transact { p -> p.copy(tracks = p.tracks.filterNot { it.id == trackId }) }
    }
    fun moveTrack(trackId: Long, newIndex: Int) {
        val t = track(trackId)
        require(newIndex in project.tracks.indices)
        val tracks = project.tracks.toMutableList()
        tracks.remove(t)
        tracks.add(newIndex, t)
        transact { it.copy(tracks = tracks) }
    }
    fun setTrackChannel(trackId: Long, fromChannel: Int, toChannel: Int) {
        require(fromChannel in 0..15 && toChannel in 0..15)
        if (fromChannel == toChannel) return
        val t = track(trackId)
        val crossing = project.notes().any { it.channel == fromChannel &&
            ((it.trackId == trackId) != (it.offTrackId == trackId)) }
        require(!crossing) { "Cross-track note endpoints must remain on the same channel" }
        replaceTrack(t.copy(events = t.events.map { e ->
            val m = e.message
            when {
                m is MidiMessage.Channel && m.channel == fromChannel ->
                    e.copy(message = m.copy(status = m.command or toChannel))
                m is MidiMessage.Meta && m.type == 0x20 && m.data == listOf(fromChannel) ->
                    e.copy(message = m.copy(data = listOf(toChannel)))
                else -> e
            }
        }))
    }
}
