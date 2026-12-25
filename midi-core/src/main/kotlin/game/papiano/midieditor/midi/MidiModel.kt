package game.papiano.midieditor.midi

import java.math.BigInteger

/** Tick-domain SMF data. Channels are zero-based (0..15), status bytes are unsigned. */
sealed interface MidiMessage {
    data class Channel(val status: Int, val data1: Int, val data2: Int = 0) : MidiMessage {
        init {
            require(status in 0x80..0xef && data1 in 0..127 && data2 in 0..127)
            require((status and 0xf0) !in listOf(0xc0, 0xd0) || data2 == 0)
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
}
data class TrackEvent(val trackId: Long, val event: MidiEvent)

data class MidiNote(
    val trackId: Long, val onEventId: Long, val offEventId: Long,
    val channel: Int, val key: Int, val startTick: Long, val endTick: Long,
    val velocity: Int, val offTrackId: Long = trackId
) {
    init {
        require(channel in 0..15 && key in 0..127 && velocity in 1..127)
        require(startTick >= 0 && endTick >= startTick)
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
    val headerExtra: List<Int> = emptyList()
) {
    init {
        require(ppq in 1..32767)
        require(tracks.isNotEmpty() && tracks.size <= 65535)
        require(headerExtra.all { it in 0..255 })
        require(tracks.map { it.id }.toSet().size == tracks.size)
        val ids = HashSet<Long>()
        tracks.forEach { t -> t.events.forEach { require(ids.add(it.id)) { "Duplicate MIDI event ID" } } }
    }
    val durationTicks: Long by lazy(LazyThreadSafetyMode.PUBLICATION) {
        tracks.maxOf { t -> t.events.maxOfOrNull { it.tick } ?: 0L }
    }
    private val sortedTimeline: List<TrackEvent> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        // Kotlin's stable sort preserves track order and same-tick in-track ordering.
        tracks.flatMap { t -> t.events.map { TrackEvent(t.id, it) } }.sortedBy { it.event.tick }
    }
    fun timeline(): List<TrackEvent> = sortedTimeline

    private val analysis: NoteAnalysis by lazy(LazyThreadSafetyMode.PUBLICATION) {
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
    fun notes(): List<MidiNote> = analysis.notes
    /** Unpaired events remain in the file; present them as warnings, never fabricate note ends. */
    fun unmatchedNoteEvents(): List<TrackEvent> = analysis.unmatched

    private val tempos by lazy(LazyThreadSafetyMode.PUBLICATION) {
        timeline().mapNotNull { e ->
            val m = e.event.message as? MidiMessage.Meta ?: return@mapNotNull null
            if (m.type != 0x51 || m.data.size != 3) return@mapNotNull null
            val v = (m.data[0] shl 16) or (m.data[1] shl 8) or m.data[2]
            if (v == 0) null else TempoEvent(e.event.tick, v, e.trackId, e.event.id)
        }
    }
    fun tempoEvents(): List<TempoEvent> = tempos
    fun timeSignatureEvents(): List<TimeSignatureEvent> = timeline().mapNotNull { e ->
        val m = e.event.message as? MidiMessage.Meta ?: return@mapNotNull null
        if (m.type != 0x58 || m.data.size != 4 || m.data[0] == 0) return@mapNotNull null
        TimeSignatureEvent(e.event.tick, m.data[0], m.data[1], m.data[2], m.data[3], e.trackId, e.event.id)
    }
    private val tempoMap by lazy(LazyThreadSafetyMode.PUBLICATION) { TempoMap(ppq, tempos) }
    fun bpmAt(tick: Long): Double = 60_000_000.0 / tempoMap.tempoAt(tick)
    fun microsAtTick(tick: Long): Long = tempoMap.microsAt(tick)
    fun tickAtMicros(micros: Long): Long = tempoMap.tickAt(micros)

    fun channelStateAt(tick: Long): List<ChannelState> {
        require(tick >= 0)
        val states = Array(16) { ChannelState(it) }
        val controls = Array(16) { mutableMapOf<Int, Int>() }
        for (e in timeline()) {
            if (e.event.tick > tick) break
            val m = e.event.message as? MidiMessage.Channel ?: continue
            val s = states[m.channel]
            states[m.channel] = when (m.command) {
                0xb0 -> {
                    if (m.data1 == 121) {
                        controls[m.channel].keys.retainAll(setOf(0, 7, 10, 32))
                        s.copy(sustain = 0, pitchBend = 8192)
                    } else {
                        controls[m.channel][m.data1] = m.data2
                        when (m.data1) {
                            0 -> s.copy(bankMsb = m.data2)
                            32 -> s.copy(bankLsb = m.data2)
                            7 -> s.copy(volume = m.data2)
                            10 -> s.copy(pan = m.data2)
                            64 -> s.copy(sustain = m.data2)
                            else -> s
                        }
                    }
                }
                0xc0 -> s.copy(program = m.data1)
                0xe0 -> s.copy(pitchBend = m.data1 or (m.data2 shl 7))
                else -> s
            }
        }
        return states.mapIndexed { i, s -> s.copy(controls = controls[i].toMap()) }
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
        data class Voice(val onset: MidiMessage.Channel, var held: Boolean = true)
        val active = Array(16) { mutableListOf<Voice>() }
        val pedal = IntArray(16)
        val setup = mutableListOf<MidiMessage.Channel>()
        for (e in timeline()) {
            if (e.event.tick >= tick) break
            val m = e.event.message as? MidiMessage.Channel ?: continue
            val voices = active[m.channel]
            if (m.isNoteOn) {
                voices.add(Voice(m))
            } else if (m.isNoteOff) {
                val i = voices.indexOfFirst { it.held && it.onset.data1 == m.data1 }
                if (i >= 0) {
                    if (pedal[m.channel] >= 64) voices[i].held = false else voices.removeAt(i)
                }
            } else {
                setup.add(m)
                if (m.command == 0xb0) {
                    when (m.data1) {
                        64 -> {
                            pedal[m.channel] = m.data2
                            if (m.data2 < 64) voices.removeAll { !it.held }
                        }
                        120 -> voices.clear()
                        121 -> { pedal[m.channel] = 0; voices.removeAll { !it.held } }
                        123, 124, 125, 126, 127 -> {
                            if (pedal[m.channel] >= 64) voices.forEach { it.held = false } else voices.clear()
                        }
                    }
                }
            }
        }
        val restored = compactChannelSetup(setup).toMutableList()
        for ((channel, voices) in active.withIndex()) {
            // Released pedal voices before held keys reduces interference for repeated pitches.
            for (v in voices.filterNot { it.held }) {
                restored.add(v.onset)
                restored.add(MidiMessage.Channel(0x80 or channel, v.onset.data1, 0))
            }
            voices.filter { it.held }.forEach { restored.add(it.onset) }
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
    private val division = BigInteger.valueOf(ppq.toLong())
    private data class Segment(val tick: Long, val numerator: BigInteger, val tempo: Int)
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
        val result = (s.numerator + BigInteger.valueOf(tick - s.tick) *
            BigInteger.valueOf(s.tempo.toLong())) / division
        return result.min(BigInteger.valueOf(Long.MAX_VALUE)).toLong()
    }
    fun tickAt(micros: Long): Long {
        require(micros >= 0)
        // Greatest tick with its (floor-rounded) microsecond timestamp <= micros.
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
