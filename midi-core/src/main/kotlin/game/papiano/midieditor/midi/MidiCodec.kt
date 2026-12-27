package game.papiano.midieditor.midi

import java.io.ByteArrayOutputStream

/** Explicit import/export failure, never silently drops a source event. */
class MidiFormatException(message: String) : IllegalArgumentException(message)

/** A user import may repair one documented nonstandard volume encoding. Private snapshots
 * always use strict read(). The caller can tell the user exactly what changed. */
data class MidiImportResult(val project: MidiProject, val correctedVolumeEvents: Int) {
    val notice: String get() = when (correctedVolumeEvents) {
        0 -> "MIDI imported"
        1 -> "MIDI imported. Corrected 1 volume value (255 → 127)."
        else -> "MIDI imported. Corrected $correctedVolumeEvents volume values (255 → 127)."
    }
}

/**
 * Standard MIDI File 0/1 (PPQ). Type 1 export preserves source tracks, their channel messages,
 * all meta-event payloads, SysEx, original tick positions and event order at the same tick.
 * Type 2 and SMPTE timebase are reported as unsupported rather than reinterpreted.
 */
object MidiCodec {
    const val MAX_FILE_BYTES = 32 * 1024 * 1024
    const val MAX_TRACKS = 4096
    const val MAX_EVENTS = 1_000_000
    const val MAX_EVENT_PAYLOAD = 1024 * 1024
    private const val MAX_DELTA = 0x0fffffffL

    fun read(bytes: ByteArray, name: String = "Imported MIDI"): MidiProject =
        decode(bytes, name, externalImport = false).project

    fun readImport(bytes: ByteArray, name: String = "Imported MIDI"): MidiImportResult =
        decode(bytes, name, externalImport = true)

    private fun decode(bytes: ByteArray, name: String, externalImport: Boolean): MidiImportResult {
        var correctedVolumeEvents = 0
        checkFormat(bytes.size <= MAX_FILE_BYTES, "MIDI exceeds supported 32 MiB limit")
        val r = Reader(bytes)
        checkFormat(r.fourCC() == "MThd", "Missing MThd MIDI header")
        val headerSize = r.u32()
        checkFormat(headerSize in 6L..(6L + MAX_EVENT_PAYLOAD), "Invalid/oversize MIDI header")
        checkFormat(headerSize <= r.remaining, "Truncated MIDI header")
        val format = r.u16()
        val count = r.u16()
        val ppq = r.u16()
        checkFormat(format == 0 || format == 1, "Only Standard MIDI File Type 0 and Type 1 are supported")
        checkFormat(count in 1..MAX_TRACKS && (format != 0 || count == 1), "Invalid/oversize MIDI track count")
        checkFormat(ppq in 1..32767, "SMPTE or zero MIDI time division is not supported")
        val extra = r.payload((headerSize - 6).toInt())
        var nextId = 0L
        val tracks = ArrayList<MidiTrack>(count)
        repeat(count) { index ->
            checkFormat(r.fourCC() == "MTrk", "Expected MTrk chunk at track ${index + 1}")
            val size = r.u32()
            checkFormat(size <= r.remaining, "Truncated MIDI track ${index + 1}")
            val t = r.subReader(size.toInt())
            var tick = 0L
            var running = -1
            var ended = false
            val events = ArrayList<MidiEvent>()
            var trackName: String? = null
            while (t.remaining > 0) {
                checkFormat(!ended, "Data after End of Track in track ${index + 1}")
                val delta = t.vlq().toLong()
                checkFormat(tick <= Long.MAX_VALUE - delta, "MIDI tick overflow")
                tick += delta
                val first = t.u8()
                val event: MidiMessage
                if (first < 0x80) {
                    checkFormat(running in 0x80..0xef, "Running status without channel status")
                    val second = if (oneData(running)) 0 else t.dataByte()
                    event = MidiMessage.Channel(running, first, second)
                } else {
                    when (first) {
                        in 0x80..0xef -> {
                            running = first
                            val d1 = t.dataByte()
                            // Some exporters write full-scale volume as an unsigned byte (FF).
                            // Accept only the value slot of an *explicit* CC7, never a status,
                            // a note/other controller or a running-status event. Do not skip bytes
                            // or resynchronize; every remaining event must still parse strictly.
                            val d2 = if (oneData(first)) 0 else if (externalImport && first in 0xb0..0xbf && d1 == 7) {
                                val value = t.u8()
                                if (value == 0xff) {
                                    correctedVolumeEvents++
                                    127
                                } else {
                                    checkFormat(value < 0x80, "Invalid MIDI data byte")
                                    value
                                }
                            } else t.dataByte()
                            event = MidiMessage.Channel(first, d1, d2)
                        }
                        0xff -> {
                            running = -1
                            val type = t.dataByte()
                            val payload = t.payload(t.vlq())
                            checkFormat(type != 0x2f || payload.isEmpty(), "Illegal End of Track length")
                            checkFormat(type != 0x51 || (payload.size == 3 && payload.any { it != 0 }),
                                "Malformed Set Tempo event")
                            checkFormat(type != 0x58 || (payload.size == 4 && payload[0] > 0),
                                "Malformed Time Signature event")
                            event = MidiMessage.Meta(type, payload)
                            if (type == 0x03 && trackName == null) {
                                trackName = String(payload.map { it.toByte() }.toByteArray(), Charsets.UTF_8)
                            }
                            if (type == 0x2f) ended = true
                        }
                        0xf0, 0xf7 -> {
                            running = -1
                            event = MidiMessage.SysEx(first, t.payload(t.vlq()))
                        }
                        else -> fail("Unsupported system status 0x${first.toString(16)} in MIDI track")
                    }
                }
                checkFormat(nextId < MAX_EVENTS, "MIDI exceeds supported event limit")
                events.add(MidiEvent(tick, nextId++, event))
            }
            checkFormat(ended, "Missing End of Track in track ${index + 1}")
            tracks.add(MidiTrack(index.toLong(), trackName ?: "Track ${index + 1}", events))
        }
        checkFormat(r.remaining == 0, "Unexpected extra chunks/data after declared MIDI tracks")
        return MidiImportResult(MidiProject(name, ppq, tracks, extra), correctedVolumeEvents)
    }

    /**
     * Explicit channel status is always written (no reliance on running status in downstream apps).
     * Existing End of Track time remains unless editing extends the track. No note-duration
     * substitutions for CC64, bank/program events, or conversion of tracks to channels.
     * For Type 1 interoperability, global tempo/time-signature events found outside the first
     * track are normalized into track 0. Original ticks, bytes and global same-tick order remain.
     * No other source meta/voice event is moved.
     */
    fun write(project: MidiProject): ByteArray = writeSource(project.playbackView())

    /** Raw, untrimmed source for the private project container, never the public export path. */
    fun writeSource(project: MidiProject): ByteArray {
        checkFormat(project.tracks.size <= MAX_TRACKS, "Project exceeds supported track limit")
        checkFormat(project.headerExtra.size <= MAX_EVENT_PAYLOAD, "Project header too large")
        val out = Sink()
        out.cc("MThd")
        out.u32(6 + project.headerExtra.size)
        out.u16(1)
        out.u16(project.tracks.size)
        out.u16(project.ppq)
        out.payload(project.headerExtra)
        var eventCount = 0L
        for (track in type1Tracks(project)) {
            val t = Sink()
            var previous = 0L
            var end = 0L
            var endMarkers = 0
            for (e in track.orderedEvents) {
                val m = e.message
                if (m is MidiMessage.Meta && m.type == 0x2f) {
                    checkFormat(m.data.isEmpty(), "Illegal End of Track length")
                    endMarkers++
                    checkFormat(endMarkers <= 1, "Duplicate End of Track")
                    end = maxOf(end, e.tick)
                    continue
                }
                eventCount++
                checkFormat(eventCount < MAX_EVENTS, "Project exceeds supported event limit")
                t.delta(e.tick - previous)
                previous = e.tick
                when (m) {
                    is MidiMessage.Channel -> {
                        t.byte(m.status)
                        t.byte(m.data1)
                        if (!oneData(m.status)) t.byte(m.data2)
                    }
                    is MidiMessage.Meta -> {
                        checkFormat(m.type != 0x51 || (m.data.size == 3 && m.data.any { it != 0 }),
                            "Malformed Set Tempo event")
                        checkFormat(m.type != 0x58 || (m.data.size == 4 && m.data[0] > 0),
                            "Malformed Time Signature event")
                        t.byte(0xff)
                        t.byte(m.type)
                        t.vlqPayload(m.data)
                    }
                    is MidiMessage.SysEx -> {
                        t.byte(m.status)
                        t.vlqPayload(m.data)
                    }
                }
            }
            eventCount++
            checkFormat(eventCount <= MAX_EVENTS, "Project exceeds supported event limit")
            t.delta(maxOf(end, previous) - previous)
            t.byte(0xff); t.byte(0x2f); t.byte(0)
            val chunk = t.bytes()
            checkFormat(out.size.toLong() + 8 + chunk.size <= MAX_FILE_BYTES, "MIDI export exceeds supported 32 MiB limit")
            out.cc("MTrk")
            out.u32(chunk.size)
            out.raw(chunk)
        }
        return out.bytes()
    }

    /** Normalize the conductor map only if necessary; conforming files keep all source order. */
    private fun type1Tracks(project: MidiProject): List<MidiTrack> {
        fun global(e: MidiEvent): Boolean {
            val type = (e.message as? MidiMessage.Meta)?.type
            return type == 0x51 || type == 0x58
        }
        // Autosave runs for every dirty snapshot. The conductor check only needs known
        // metadata, not a scan/set allocation per note or a full merged voice-event timeline.
        if (project.tracks.drop(1).none { t -> t.metaEvents.any(::global) }) return project.tracks
        val map = project.orderedMetaEvents().map { it.event }.filter(::global)
        val first = project.tracks.first()
        val metaByTick = map.groupBy { it.tick }
        val firstByTick = first.events.filterNot(::global).groupBy { it.tick }
        val ticks = (firstByTick.keys + metaByTick.keys).sorted()
        val firstEvents = ticks.flatMap { tick ->
            // Track names/other original events keep their order; tempo map precedes notes.
            val own = firstByTick[tick].orEmpty()
            val globals = metaByTick[tick].orEmpty()
            val leading = own.takeWhile { it.message is MidiMessage.Meta && it.message.type != 0x2f }
            leading + globals + own.drop(leading.size)
        }
        return listOf(first.copy(events = firstEvents)) + project.tracks.drop(1).map { t ->
            t.copy(events = t.events.filterNot(::global))
        }
    }

    private fun oneData(status: Int): Boolean = (status and 0xf0) == 0xc0 || (status and 0xf0) == 0xd0
    private fun checkFormat(condition: Boolean, reason: String) { if (!condition) fail(reason) }
    private fun fail(reason: String): Nothing = throw MidiFormatException(reason)

    private class Reader(private val bytes: ByteArray, private var pos: Int = 0, private val end: Int = bytes.size) {
        val remaining: Int get() = end - pos
        fun u8(): Int {
            if (pos >= end) fail("Unexpected end of MIDI file")
            return bytes[pos++].toInt() and 255
        }
        fun dataByte(): Int = u8().also { checkFormat(it < 0x80, "Invalid MIDI data byte") }
        fun u16(): Int = (u8() shl 8) or u8()
        fun u32(): Long = (u8().toLong() shl 24) or (u8().toLong() shl 16) or
            (u8().toLong() shl 8) or u8().toLong()
        fun fourCC(): String = buildString(4) { repeat(4) { append(u8().toChar()) } }
        fun vlq(): Int {
            var value = 0
            repeat(4) {
                val b = u8()
                value = (value shl 7) or (b and 127)
                if ((b and 128) == 0) return value
            }
            fail("MIDI VLQ exceeds 4 bytes")
        }
        fun payload(size: Int): List<Int> {
            checkFormat(size in 0..MAX_EVENT_PAYLOAD, "Oversize MIDI event payload")
            checkFormat(size <= remaining, "Truncated MIDI event payload")
            // ArrayList of cached unsigned Int boxes keeps binary payload bounded and lossless.
            val result = ArrayList<Int>(size)
            repeat(size) { result.add(u8()) }
            return result
        }
        fun subReader(size: Int): Reader {
            checkFormat(size in 0..remaining, "Invalid MIDI chunk size")
            val start = pos
            pos += size
            return Reader(bytes, start, pos)
        }
    }

    private class Sink {
        private val out = ByteArrayOutputStream()
        val size: Int get() = out.size()
        fun byte(v: Int) {
            checkFormat(out.size() < MAX_FILE_BYTES, "Oversize MIDI chunk")
            out.write(v)
        }
        fun cc(s: String) { s.forEach { byte(it.code) } }
        fun u16(v: Int) { byte(v ushr 8); byte(v and 255) }
        fun u32(v: Int) { byte(v ushr 24); byte(v ushr 16); byte(v ushr 8); byte(v) }
        fun payload(values: List<Int>) { values.forEach { byte(it) } }
        fun raw(values: ByteArray) {
            checkFormat(out.size().toLong() + values.size <= MAX_FILE_BYTES, "Oversize MIDI chunk")
            out.write(values)
        }
        fun vlqPayload(payload: List<Int>) {
            checkFormat(payload.size <= MAX_EVENT_PAYLOAD, "Oversize MIDI event payload")
            delta(payload.size.toLong())
            payload(payload)
        }
        fun delta(v: Long) {
            checkFormat(v in 0..MAX_DELTA, "MIDI delta too large; cannot export without changing source")
            val x = v.toInt()
            if (x >= 0x200000) byte(((x ushr 21) and 127) or 128)
            if (x >= 0x4000) byte(((x ushr 14) and 127) or 128)
            if (x >= 0x80) byte(((x ushr 7) and 127) or 128)
            byte(x and 127)
        }
        fun bytes(): ByteArray = out.toByteArray()
    }
}
