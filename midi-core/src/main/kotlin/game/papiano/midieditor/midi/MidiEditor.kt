package game.papiano.midieditor.midi

import kotlin.math.roundToInt

data class NewMidiNote(val trackId: Long, val channel: Int, val key: Int,
    val startTick: Long, val endTick: Long, val velocity: Int)
data class RecordedControl(val trackId: Long, val channel: Int, val tick: Long,
    val controller: Int, val value: Int)
data class PendingChannelTake(val id:String,val channel:Int,val startTick:Long,val endTick:Long,
    val notes:List<NewMidiNote>,val controls:List<RecordedControl>)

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
    private var nextEventId = nextId(initial.maxEventId)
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
        val candidate = transform(previous)
        if (candidate == previous) return
        // CLP1/2 has no lane-role field. Materialize the editable legacy lane before a
        // channel edit changes the row's CC-only shape; the public SMF remains unmodified.
        val inherited = previous.clipLayout.asSequence().filterNot{it.pedalOwner}
            .map{it.trackId}.distinct().filter{previous.sustainChannelForTrack(it)!=null}.toSet()
        val next = if(inherited.isEmpty() || candidate.clipLayout.none{!it.pedalOwner && it.trackId in inherited}) candidate
            else candidate.copy(clipLayout=candidate.clipLayout.map{if(it.trackId in inherited)it.copy(pedalOwner=true) else it})
        // An authored clip changes audible MIDI without changing raw source. Never publish
        // edits which only fail later while playing/exporting, or silently lose note pairings.
        if(next.clipLayout.isNotEmpty())next.playbackView()
        // Honor fresh IDs supplied by explicit public transactions; never reuse an ID after undo.
        val maxEvent = next.maxEventId
        if (maxEvent >= nextEventId) nextEventId = nextId(maxEvent)
        val maxTrack = next.tracks.maxOf { it.id }
        if (maxTrack >= nextTrackId) nextTrackId = nextId(maxTrack)
        past.addLast(previous)
        val maxHistoryEventSlots = 2_000_000L
        fun cost(p:MidiProject)=p.tracks.sumOf{it.events.size.toLong()}+p.ownedNotes.sumOf{2L+it.spans.size}
        var slots = past.sumOf(::cost)
        while (past.size > 1 && (past.size > historyLimit || slots > maxHistoryEventSlots)) {
            slots -= cost(past.removeFirst())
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
    private fun pedalOwner(trackId:Long):Boolean {
        val owner=project.pedalLaneForTrack(trackId)
        require(owner==null || owner==trackId){"Edit the shared channel pedal lane instead of its imported source row"}
        return owner!=null
    }
    /** Clip gestures commit once; source notes/controllers are untouched until audible rendering. */
    private fun changeClip(trackId:Long, clipId:Long, owned:((MidiProject,List<MidiClip>)->List<OwnedMidiNote>)?=null, change:(List<MidiClip>,MidiClip)->List<MidiClip>) {
        val row=project.clipLayout.filter{it.trackId==trackId}.ifEmpty{project.clipsForTrack(trackId)}
        val original=row.firstOrNull{it.id==clipId} ?: throw IllegalArgumentException("Clip no longer exists")
        val pedal=pedalOwner(trackId)
        val replacements=change(row,original).map { if(pedal)it.copy(pedalOwner=true) else it }
        validateClips(replacements)
        require(replacements.all{it.endTick<=0x0fffffffL && it.sourceAt(it.endTick)<=0x0fffffffL}){"Clip range exceeds supported MIDI time"}
        transact{ p -> p.copy(clipLayout=p.clipLayout.filterNot{it.trackId==trackId}+replacements.sortedBy{it.startTick},ownedNotes=owned?.invoke(p,replacements)?:p.ownedNotes).also{it.playbackView()} }
    }

    /** An empty clip is an authored range, not a fake MIDI note. Allocate it independent clean
     * source space when the requested timeline lies over another clip's hidden source material. */
    /** Meter-relative floor, never rounding forward past the tapped line. Snap Off uses
     * the beat for arrangement insertion only; note editing/recording remains unquantized. */
    fun createDefaultClip(trackId:Long,tick:Long,step:Long=0):Long{
        require(tick in 0..0x0fffffffL)
        val meter=project.timeSignatureEvents().lastOrNull{it.tick<=tick && it.numerator>0 && it.denominator!=null}
        val quarter4=project.ppq*4L
        val denominator=(meter?.denominator?:4L).coerceAtMost(quarter4)
        val origin=meter?.tick?:0L
        val elapsed=tick-origin
        // Use the exact rational beat, rounding its absolute boundary only once.
        val beatIndex=((elapsed+1)*denominator-1)/quarter4
        val start=origin+if(step>0)elapsed/step*step else beatIndex*quarter4/denominator
        val phase=start-origin
        val atBeat=((phase+1)*denominator-1)/quarter4
        // Preserve the phase of an exact rational beat boundary (e.g. 481 PPQ, 7/8).
        // An off-beat manual subdivision keeps its tick offset from that boundary.
        val beats=(meter?.numerator?:4).toLong()
        val end=start+((atBeat+beats)*quarter4/denominator-atBeat*quarter4/denominator)
        val row=project.clipsForTrack(trackId)
        require(row.none{start in it.startTick until it.endTick}){"A clip already occupies this grid line"}
        val limit=row.filter{it.startTick>start}.minOfOrNull{it.startTick}?:0x0fffffffL
        return createClip(trackId,start,minOf(limit,end,0x0fffffffL))
    }
    fun createClip(trackId:Long,startTick:Long,endTick:Long):Long {
        val plan=project.planNewClip(trackId,startTick,endTick)
        transact{p->p.copy(clipLayout=p.clipLayout.filterNot{it.trackId==trackId}+plan.row)}
        return plan.window.id
    }

    /** Commit private source material and layout together. No user-visible intermediate clip,
     * independent note endpoints, and exactly one undo including an empty clip's silence. */
    fun pasteClip(clipboard:MidiClipClipboard,targetTrackId:Long,targetTick:Long):Long {
        project.validateClipPaste(clipboard,targetTrackId,targetTick)
        val destinationNotes=clipboard.notes.forClipDestination(project.clipPasteChannel(clipboard,targetTrackId))
        val stage=MidiEditor(project,1)
        stage.nextEventId=nextEventId
        val id=stage.createClip(targetTrackId,targetTick,checkedAdd(targetTick,clipboard.durationTicks))
        if(!clipboard.notes.isEmpty) {
            val onset=checkedAdd(targetTick,clipboard.notes.originTick-clipboard.originTick)
            stage.pasteFrame(destinationNotes,targetTrackId,onset,timeline=true)
        }
        transact{stage.project}
        return id
    }

    /** A tombstone keeps hidden source data out of playback and prevents implicit-import
     * defaults from resurrecting the last deleted clip. Undo restores the original object. */
    fun deleteClip(trackId:Long,clipId:Long)=changeClip(trackId,clipId){row,c->
        row.map{if(it.id==c.id)it.copy(deleted=true)else it}
    }
    fun splitClip(trackId:Long,clipId:Long,tick:Long)=changeClip(trackId,clipId,owned={p,replacements->
        val c=replacements.first{it.id==clipId};val right=replacements.maxBy{it.id}
        val boundary=tick-c.offset
        p.ownedNotes.map{o->if(o.note.trackId!=trackId || o.spans.none{it.clipId==clipId})o else
            o.copy(spans=o.spans.flatMap{s->if(s.clipId!=clipId)listOf(s) else buildList {
                if(s.from<boundary)add(s.copy(until=minOf(s.until,boundary)))
                if(s.until>boundary)add(s.copy(clipId=right.id,from=maxOf(s.from,boundary)))
            }})}
    }){ row,c ->
        require(tick>c.startTick && tick<c.endTick){"Split inside the clip, not at its edge"}
        val split=shiftTick(tick,-c.offset).coerceIn(c.sourceStart,c.sourceEnd)
        val next=Math.addExact(row.maxOf{it.id},1L)
        row.filterNot{it.id==c.id}+listOf(c.copy(endTick=tick,sourceEnd=split),
            c.copy(id=next,startTick=tick,sourceStart=split))
    }
    fun resizeClip(trackId:Long,clipId:Long,startTick:Long,endTick:Long)=changeClip(trackId,clipId){row,c->
        val resized=c.copy(startTick=startTick,endTick=endTick)
        // Note clip edges are timeline bounds, not ownership transfers. The raw source gate
        // stays fixed, so free padding is silent unless this clip owns notes there. validateClips
        // still rejects visible same-track overlap, including for a completely empty clip.
        if(project.sustainChannelForTrack(trackId)!=null) {
            require(startTick>=c.offset && resized.sourceAt(startTick)>=c.sourceStart && resized.sourceAt(endTick)<=c.sourceEnd) {
                "Sustain clip cannot extend beyond its pedal source"
            }
        }
        row.map{if(it.id==c.id)resized else it}
    }
    fun moveClip(trackId:Long,clipId:Long,startTick:Long)=changeClip(trackId,clipId){row,c->
        require(startTick>=0){"Clip cannot start before zero"}
        val delta=startTick-c.startTick
        row.map{if(it.id==c.id)c.copy(startTick=startTick,endTick=Math.addExact(c.endTick,delta),
            offset=Math.addExact(c.offset,delta))else it}
    }

    /** Transfer a clip, including trimmed-away note material, as one reversible edit.
     * A split note is intersected with the clip's source ownership, not its visible window.
     * Independent channel automation stays on its own lane; never discard a recorded pedal take. */
    fun moveClipToTrack(trackId:Long,clipId:Long,targetTrackId:Long,startTick:Long):Long {
        if(targetTrackId==trackId){moveClip(trackId,clipId,startTick);return clipId}
        val p=project
        val src=track(trackId);val dst=track(targetTrackId)
        require(!src.isChannelSetup && !dst.isChannelSetup && p.pedalLaneForTrack(trackId)==null &&
            p.pedalLaneForTrack(targetTrackId)==null){"Choose a note track, not a channel or sustain lane"}
        require(!p.isRecordedTake(trackId) || src.summary.pedalMask==0){"This recorded take owns pedal events and cannot be moved to another track"}
        val oldRow=p.clipLayout.filter{it.trackId==trackId}.ifEmpty{p.clipsForTrack(trackId)}
        val c=requireNotNull(oldRow.firstOrNull{it.id==clipId && !it.deleted}){"Clip no longer exists"}
        val plan=p.planNewClip(targetTrackId,startTick,Math.addExact(startTick,c.endTick-c.startTick))
        val out=plan.window
        val shift=out.sourceAt(startTick)-(c.startTick-c.offset)
        val material=p.rollNoteIndex(trackId,clipId).notesForTrack(trackId).mapNotNull{n->
            val own=p.ownedByOn[n.onEventId]
            val span=own?.spans?.singleOrNull{it.clipId==clipId}
            val lo=span?.from?:c.sourceStart;val hi=span?.until?:c.sourceEnd
            val a=maxOf(n.startTick,lo);val b=minOf(n.endTick,hi)
            if(a<b || a==b && n.startTick==n.endTick && a in lo until hi)
                n.copy(startTick=a+shift,endTick=b+shift) else null
        }
        val channels=material.mapTo(linkedSetOf()){it.channel}.ifEmpty{src.arrangementChannels.toMutableSet()}
        val dest=dst.arrangementChannels
        require(dest.isNotEmpty()){"Choose a note track with a MIDI channel"}
        val route=if(dest.containsAll(channels))null else {
            require(dest.size==1 && channels.size==1){"Destination must support all source channels"};dest.single()
        }
        val transferred=material.map{n->
            val off=p.eventById(n.offTrackId,n.offEventId)?.message as? MidiMessage.Channel
                ?:throw IllegalArgumentException("Missing MIDI release")
            OwnedMidiNote(n.copy(trackId=targetTrackId,offTrackId=targetTrackId,onEventId=eventId(),offEventId=eventId(),channel=route?:n.channel),
                off.command,off.data2,listOf(ClipNoteSpan(out.id)))
        }
        val layout=p.clipLayout.filterNot{it.trackId==trackId || it.trackId==targetTrackId}+
            oldRow.map{if(it.id==clipId)it.copy(deleted=true)else it}+plan.row
        transact{p.copy(clipLayout=layout,ownedNotes=p.ownedNotes+transferred)}
        return out.id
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
        require(startTick >= 0 && endTick >= startTick && endTick<=0x0fffffffL){"Note exceeds supported MIDI time range"}
    }
    private fun noteEvents(channel: Int, key: Int, startTick: Long, endTick: Long, velocity: Int): List<MidiEvent> {
        checkNote(channel, key, startTick, endTick, velocity)
        return listOf(channelEvent(startTick, 0x90, channel, key, velocity),
            channelEvent(endTick, 0x80, channel, key))
    }

    private fun checkClipRange(trackId:Long,start:Long,end:Long) =
        project.requireEditableNoteRange(trackId,start,end)

    /** Insert a note; never alters CC64 to simulate its length. */
    fun insertNote(trackId: Long, channel: Int, key: Int, startTick: Long, endTick: Long, velocity: Int, ownerClipId:Long?=null): MidiNote {
        require(endTick > startTick) { "New notes need nonzero duration" }
        val t = track(trackId)
        if(ownerClipId!=null){
            val c=requireNotNull(project.clipsForTrack(trackId).firstOrNull{it.id==ownerClipId})
            require(startTick+c.offset in c.startTick until c.endTick && endTick+c.offset<=c.endTick && project.pedalLaneForTrack(trackId)==null)
            if(startTick<c.sourceStart || endTick>c.sourceEnd){
                val n=MidiNote(trackId,eventId(),eventId(),channel,key,startTick,endTick,velocity)
                val o=OwnedMidiNote(n,0x80,0,listOf(ClipNoteSpan(ownerClipId)))
                transact{p->p.copy(clipLayout=if(p.clipLayout.none{it.trackId==trackId})p.clipLayout+p.clipsForTrack(trackId) else p.clipLayout,ownedNotes=p.ownedNotes+o)}
                return n
            }
        }
        checkClipRange(trackId,startTick,endTick)
        val pair = noteEvents(channel, key, startTick, endTick, velocity)
        val result = MidiNote(trackId, pair[0].id, pair[1].id, channel, key, startTick, endTick, velocity)
        transact{p-> val candidate=p.copy(tracks=p.tracks.map{if(it.id==trackId)t.copy(events=mergeNewNotes(t.events,pair))else it});verifyNotePairs(candidate,p.notes()+result);candidate }
        return result
    }

    /** Arm only selects an existing instrument. Empty stop/cancel never creates a track.
     * Raw timestamps are timeline ticks; source IDs from the live input are intentionally ignored. */
    fun commitChannelTake(channel:Int,startTick:Long,endTick:Long,notes:List<NewMidiNote>,controls:List<RecordedControl>,takeId:String?=null):Long? {
        if(notes.isEmpty() && controls.isEmpty())return null
        require(takeId==null || java.util.UUID.fromString(takeId).toString()==takeId){"Invalid take identity"}
        if(takeId!=null && project.committedTakeId==takeId)return null
        require(channel in 0..15 && startTick>=0 && endTick>=startTick)
        require(project.tracks.any{channel in it.channelNumbers}){"Choose an existing channel"}
        require(project.tracks.size<MidiCodec.MAX_TRACKS){"Track limit reached"}
        val unique=LinkedHashMap<Pair<Long,Int>,Int>()
        for(c in controls){
            require(c.channel==channel && c.tick>=0 && c.controller in 0..127 && c.value in 0..127)
            unique[c.tick to c.controller]=c.value
        }
        // Latest actually-recorded automation is the channel-wide authored value. Replace
        // only identical controller/timestamp identities within the same atomic undo.
        val changes=HashMap<Long,MutableSet<Long>>()
        val updated=HashMap<Long,MutableList<MidiEvent>>()
        val pedalRow=project.sustainTrackForChannel(channel)
        val arrangedPedal=pedalRow!=null && project.clipLayout.any{it.trackId==pedalRow}
        for((k,v) in unique.toMap()){
            // Pedal overrides belong to the take. Resolve collisions on the audible projection,
            // never destructively replace a backing point in the private source.
            if(k.second==64)continue
            // Recording time is always audible timeline time. A hidden source point at the
            // same numerical tick is unrelated; never overwrite it with a new performance.
            val existing=project.controlIndex.query(channel,k.second,k.first,k.first)
            if(existing.isNotEmpty()){
                val first=existing.first()
                if(existing.size>1 || (first.event.message as MidiMessage.Channel).data2!=v) {
                    for(e in existing)changes.getOrPut(e.trackId){HashSet()}.add(e.event.id)
                    updated.getOrPut(first.trackId){ArrayList()}.add(first.event.copy(message=MidiMessage.Channel(0xb0 or channel,k.second,v)))
                }
                unique.remove(k)
            }
        }
        if(notes.isEmpty() && unique.isEmpty() && updated.isEmpty())return null
        require(project.tracks.sumOf{it.events.size.toLong()}+notes.size.toLong()*2+unique.size+3<=MidiCodec.MAX_EVENTS){"Recording exceeds the MIDI event limit"}
        val rangeStart=minOf(startTick,notes.minOfOrNull{it.startTick}?:startTick,unique.keys.minOfOrNull{it.first}?:startTick)
        val rangeEnd=maxOf(endTick,Math.addExact(rangeStart,1L),notes.maxOfOrNull{it.endTick}?:0L,controls.maxOfOrNull{it.tick}?:0L)
        require(rangeEnd<=0x0fffffffL){"Take exceeds MIDI time range"}
        val id=trackId()
        val names=project.tracks.mapTo(HashSet()){it.name}
        var number=1;while("Take $number" in names)number++
        val name="Take $number"
        val base=listOf(MidiEvent(0,eventId(),MidiMessage.Meta(3,midiText(name))),
            MidiEvent(0,eventId(),MidiMessage.Meta(0x20,listOf(channel))),
            MidiEvent(0,eventId(),MidiMessage.Meta(0x04,RECORDED_TAKE_INSTRUMENT)),
            MidiEvent(rangeEnd,eventId(),MidiMessage.Meta(0x2f,emptyList())))
        val additions=ArrayList<MidiEvent>(notes.size*2+unique.size)
        unique.forEach{(k,v)->additions.add(channelEvent(k.first,0xb0,channel,k.second,v))}
        val expected=notes.map { n->
            require(n.channel==channel && n.endTick>n.startTick){"Invalid note in recorded channel"}
            val pair=noteEvents(channel,n.key,n.startTick,n.endTick,n.velocity);additions.addAll(pair)
            MidiNote(id,pair[0].id,pair[1].id,channel,n.key,n.startTick,n.endTick,n.velocity)
        }
        val row=MidiTrack(id,name,mergeNewNotes(base,additions))
        val c=MidiClip(0L,id,0L,Long.MAX_VALUE,rangeStart,rangeEnd)
        val last=project.tracks.indexOfLast{channel in it.channelNumbers && (arrangedPedal || it.sustainRowChannel==null)}
        transact{p->
            val rows=p.tracks.map{t->
                val ids=changes[t.id]?:return@map t
                t.copy(events=mergeNewNotes(t.events.filterNot{it.id in ids},updated[t.id].orEmpty()))
            }.toMutableList()
            rows.add(if(last<0)rows.size else last+1,row)
            val candidate=p.copy(tracks=rows,clipLayout=p.clipLayout+c,committedTakeId=takeId?:p.committedTakeId)
            verifyNotePairs(candidate,p.notes()+expected)
            candidate
        }
        return id
    }

    /** Batch a live take in one immutable edit. Timing and velocity are never quantized. */
    fun insertNoteBatch(notes: List<NewMidiNote>): List<MidiNote> = commitRecording(notes, emptyList())

    /**
     * Record note pairs and channel-wide CC changes in one transaction. A newly recorded
     * controller replaces only the same channel/controller/tick (latest value at that tick);
     * all distinct timestamps, other controllers, tracks and source meta remain untouched.
     */
    fun commitRecording(notes: List<NewMidiNote>, controls: List<RecordedControl>): List<MidiNote> {
        if (notes.isEmpty() && controls.isEmpty()) return emptyList()
        val trackOrder = project.tracks.mapIndexed { i, t -> t.id to i }.toMap()
        notes.forEach { n ->
            require(n.trackId in trackOrder && n.endTick > n.startTick)
            checkNote(n.channel, n.key, n.startTick, n.endTick, n.velocity)
            checkClipRange(n.trackId,n.startTick,n.endTick)
        }
        data class Key(val channel: Int, val controller: Int, val tick: Long)
        data class At(val channel: Int, val tick: Long)
        val controlByKey = LinkedHashMap<Key, RecordedControl>()
        controls.forEach { c ->
            require(c.trackId in trackOrder && c.channel in 0..15 && c.tick >= 0 &&
                c.controller in 0..127 && c.value in 0..127)
            controlByKey[Key(c.channel, c.controller, c.tick)] = c
        }
        require(project.tracks.sumOf { it.events.size.toLong() } + notes.size.toLong() * 2 + controlByKey.size <= MidiCodec.MAX_EVENTS) {
            "Recording exceeds the MIDI event limit"
        }
        val requestedAt = controlByKey.keys.mapTo(HashSet()) { At(it.channel, it.tick) }
        val firstAt = HashMap<At, Int>()
        // One pass through source events for all controller boundaries.
        project.tracks.forEachIndexed { index, t ->
            for (e in t.events) {
                val m = e.message as? MidiMessage.Channel ?: continue
                val at = At(m.channel, e.tick)
                if (at in requestedAt) firstAt.putIfAbsent(at, index)
            }
        }
        for (n in notes) for (tick in listOf(n.startTick, n.endTick)) {
            val at = At(n.channel, tick)
            if (at in requestedAt) firstAt.merge(at, trackOrder.getValue(n.trackId)) { a, b -> minOf(a, b) }
        }
        val additions = HashMap<Long, MutableList<MidiEvent>>()
        controlByKey.forEach { (k, c) ->
            val row = minOf(trackOrder.getValue(c.trackId), firstAt[At(k.channel, k.tick)] ?: Int.MAX_VALUE)
            additions.getOrPut(project.tracks[row].id) { ArrayList() }
                .add(channelEvent(c.tick, 0xb0, c.channel, c.controller, c.value))
        }
        val copies = notes.map { n ->
            val pair = noteEvents(n.channel, n.key, n.startTick, n.endTick, n.velocity)
            additions.getOrPut(n.trackId) { ArrayList() }.addAll(pair)
            MidiNote(n.trackId, pair[0].id, pair[1].id, n.channel, n.key, n.startTick, n.endTick, n.velocity)
        }
        transact { p -> val candidate=p.copy(tracks = p.tracks.map { t ->
            val merged = additions[t.id]
            val base = if (controlByKey.isEmpty()) t.events else t.events.filterNot { e ->
                val m = e.message as? MidiMessage.Channel
                m != null && m.command == 0xb0 && Key(m.channel, m.data1, e.tick) in controlByKey
            }
            if (merged == null && base.size == t.events.size) t
            else t.copy(events = mergeNewNotes(base, merged.orEmpty()))
        });if(copies.isNotEmpty())verifyNotePairs(candidate,p.notes()+copies);candidate }
        return copies
    }

    /** Validate stale/foreign selections before touching the project. */
    private fun currentNotes(selection: List<MidiNote>): List<MidiNote> {
        return selection.distinctBy { it.onEventId }.map { note ->
            require(project.noteIndex.byId(note.onEventId) == note) { "MIDI note changed; reselect it before editing" }
            note
        }
    }

    fun updateNote(note: MidiNote, startTick: Long = note.startTick, endTick: Long = note.endTick,
        key: Int = note.key, velocity: Int = note.velocity, channel: Int = note.channel) {
        val changesPairing = startTick != note.startTick || endTick != note.endTick ||
            key != note.key || channel != note.channel
        editNotesInternal(listOf(note), verifyPairs = changesPairing) { it.copy(startTick = startTick,
            endTick = endTick, key = key, velocity = velocity, channel = channel) }
    }
    fun editNotes(notes: List<MidiNote>, transform: (MidiNote) -> MidiNote) =
        editNotesInternal(notes, verifyPairs = false, transform)

    private fun editNotesInternal(notes: List<MidiNote>, verifyPairs: Boolean, transform: (MidiNote) -> MidiNote) {
        val selection = currentNotes(notes)
        if (selection.isEmpty()) return
        val replacements = HashMap<Long, MidiEvent>()
        val affectedTracks = HashSet<Long>()
        val intended = HashMap<Long, MidiNote>()
        var pairingChanged=verifyPairs
        for (old in selection) {
            val n = transform(old)
            require(n.trackId == old.trackId && n.offTrackId == old.offTrackId &&
                n.onEventId == old.onEventId && n.offEventId == old.offEventId) {
                "Use copy or a dedicated track action to move notes across tracks"
            }
            val o=project.ownedByOn[old.onEventId]
            if(o!=null){
                if(n==old)continue
                require(n.startTick in -MAX_TICK..MAX_TICK && n.endTick in n.startTick..MAX_TICK)
                require(o.spans.any{s->project.clipsByKey[n.trackId to s.clipId]?.let{c->
                    !c.deleted && n.startTick+c.offset in 0..MAX_TICK && n.endTick+c.offset in 0..MAX_TICK}==true}){"Note exceeds project time"}
                intended[n.onEventId]=n
                continue
            }
            checkNote(n.channel, n.key, n.startTick, n.endTick, n.velocity)
            if (n == old) continue
            if(n.startTick!=old.startTick || n.endTick!=old.endTick){
                checkClipRange(old.trackId,old.startTick,old.endTick)
                checkClipRange(n.trackId,n.startTick,n.endTick)
            }
            if(n.startTick!=old.startTick||n.endTick!=old.endTick||n.key!=old.key||n.channel!=old.channel)pairingChanged=true
            intended[n.onEventId] = n
            affectedTracks.add(n.trackId); affectedTracks.add(n.offTrackId)
            val originalOff = requireNotNull(project.eventById(old.offTrackId,old.offEventId)).message as MidiMessage.Channel
            replacements[n.onEventId] = MidiEvent(n.startTick, n.onEventId,
                MidiMessage.Channel(0x90 or n.channel, n.key, n.velocity))
            replacements[n.offEventId] = MidiEvent(n.endTick, n.offEventId,
                MidiMessage.Channel(originalOff.command or n.channel, n.key, originalOff.data2))
        }
        if (intended.isEmpty()) return
        transact { p ->
            val candidate = p.copy(tracks = p.tracks.map { t ->
                if (t.id !in affectedTracks) t else {
                    val changed = t.events.filter { it.id in replacements }
                    // Retain exact source ordering for velocity-only changes or same-tick edits.
                    val stationary = t.events.mapNotNull { e ->
                        val r = replacements[e.id] ?: return@mapNotNull e
                        if (r.tick == e.tick) r else null
                    }
                    val moved = changed.mapNotNull { e -> replacements[e.id]?.takeIf { it.tick != e.tick } }
                    t.copy(events = mergeNewNotes(stationary, moved))
                }
            },ownedNotes=p.ownedNotes.map{o->intended[o.note.onEventId]?.let{o.copy(note=it)}?:o})
            if (pairingChanged) {
                if (p.locallyPaired && candidate.locallyPaired) {
                    // Immutable untouched tracks have identical pairings. Validate only changed
                    // tracks, including their untouched neighbours (crossing same-pitch notes).
                    for (before in p.tracks) if (before.id in affectedTracks) {
                        val after = candidate.tracks.first { it.id == before.id }
                        require(before.localNotes.notes.size == after.localNotes.notes.size &&
                            before.localNotes.notes.all { old ->
                                after.localNoteById(old.onEventId) == (intended[old.onEventId] ?: old)
                            }) { "This edit would create ambiguous same-pitch MIDI note pairing; choose another position" }
                    }
                } else {
                    // Unmatched or cross-track endpoints require global source-order verification.
                    verifyNotePairs(candidate, p.notes().map { intended[it.onEventId] ?: it })
                }
            }
            candidate
        }
    }

    private fun selectedNotes(selectedIds: Set<Long>): List<MidiNote> {
        return selectedIds.map { id ->
            requireNotNull(project.noteIndex.byId(id)) { "Selection changed; select notes again" }
        }.sortedWith(compareBy<MidiNote> { it.startTick }.thenBy { it.onEventId })
    }

    /**
     * One atomic drag for a single note or selected frame. Resize preserves starts, velocity,
     * channel and the original off encoding; movement preserves duration and track membership.
     * MIDI has no explicit note-pair IDs, so reject edits that cannot survive a save/re-open.
     */
    fun transformFrame(ids: Set<Long>, tickDelta: Long, pitchDelta: Int, resize: Boolean) {
        if (ids.isEmpty() || (tickDelta == 0L && (resize || pitchDelta == 0))) return
        val selected = selectedNotes(ids)
        editNotesInternal(selected, verifyPairs = true) { n ->
            if (resize) {
                val minimum = Math.addExact(n.startTick, 1L)
                val end = if (tickDelta < 0L && tickDelta <= minimum - n.endTick) minimum
                    else Math.addExact(n.endTick, tickDelta).coerceAtLeast(minimum)
                n.copy(endTick = end)
            } else {
                n.copy(startTick = Math.addExact(n.startTick, tickDelta),
                    endTick = Math.addExact(n.endTick, tickDelta), key = Math.addExact(n.key, pitchDelta))
            }
        }
    }

    /** Resize both ends independently; multi-note resize shares one delta and never crosses
     * the opposite edge. Existing source/off pairing, channels and release velocity survive. */
    fun transformFrame(ids:Set<Long>,tickDelta:Long,pitchDelta:Int,part:NoteTransform) {
        if(part==NoteTransform.MOVE) return transformFrame(ids,tickDelta,pitchDelta,false)
        if(ids.isEmpty() || tickDelta==0L)return
        val notes=selectedNotes(ids)
        val lo:Long;val hi:Long
        if(part==NoteTransform.LEFT) {
            lo=notes.maxOf{n->(if(n.onEventId in project.ownedByOn)-MAX_TICK else 0L)-n.startTick}
            hi=notes.minOf{(it.endTick-it.startTick-1L).coerceAtLeast(0L)}
        } else {
            lo=-notes.minOf{(it.endTick-it.startTick-1L).coerceAtLeast(0L)}
            hi=0x0fffffffL-notes.maxOf{it.endTick}
        }
        require(lo<=hi){"No room to resize these notes"}
        val d=tickDelta.coerceIn(lo,hi)
        editNotesInternal(notes,verifyPairs=true){n->
            if(part==NoteTransform.LEFT)n.copy(startTick=n.startTick+d) else n.copy(endTick=n.endTick+d)
        }
    }

    /** Non-gesture equivalent of dragging note ends: exact duration in MIDI ticks. */
    fun setFrameLength(ids: Set<Long>, duration: Long) {
        require(duration > 0) { "Note length must be at least one tick" }
        editNotesInternal(selectedNotes(ids), verifyPairs = true) { n ->
            n.copy(endTick = Math.addExact(n.startTick, duration))
        }
    }

    /** Quantize selected note onsets only; durations, channels, release encoding and CC stay intact. */
    fun snapFrame(selectedIds: Set<Long>, grid: Long, timeline:Boolean=false,ownerClipId:Long?=null): List<MidiNote> {
        require(grid > 0) { "Enable a positive snap grid" }
        val notes = selectedNotes(selectedIds)
        editNotesInternal(notes, verifyPairs = true) { old ->
            val owned=ownerClipId?.takeIf{project.isClipOwnedNote(old.trackId,it,old.onEventId)}?.let{project.clipsByKey[old.trackId to it]}
            val c=owned?:if(timeline)project.wholeTimelineClip(old)else null
            val time=MidiFrame.snapTick(c?.let{old.startTick+it.offset}?:old.startTick,grid)
            val duration=old.endTick-old.startTick
            if(c!=null && owned==null)require(time>=c.startTick && time<c.endTick && duration<=c.endTick-time){
                "Snapping would cross this clip boundary"
            }
            val start=c?.let{time-it.offset}?:time
            old.copy(startTick=start,endTick=Math.addExact(start,duration))
        }
        return selectedNotes(selectedIds)
    }

    /** Delete complete note pairs in one transaction, including genuine cross-track endpoints. */
    fun deleteFrame(selectedIds: Set<Long>,timeline:Boolean=false) {
        if(timeline)project.requireWholeTimelineNotes(selectedIds)
        deleteNotes(selectedNotes(selectedIds))
    }

    private fun verifyNotePairs(candidate: MidiProject, expected: List<MidiNote>) {
        val actual = candidate.notes().associateBy { it.onEventId }
        require(actual.size == expected.size && expected.all { actual[it.onEventId] == it }) {
            "This edit would create ambiguous same-pitch MIDI note pairing; choose another position"
        }
    }

    fun deleteNote(note: MidiNote) = deleteNotes(listOf(note))
    fun deleteNotes(notes: List<MidiNote>) {
        val selected = currentNotes(notes)
        if (selected.isEmpty()) return
        val ids = HashMap<Long, MutableSet<Long>>()
        for (n in selected) {
            ids.getOrPut(n.trackId) { HashSet() }.add(n.onEventId)
            ids.getOrPut(n.offTrackId) { HashSet() }.add(n.offEventId)
        }
        transact { p -> p.copy(tracks = p.tracks.map { t ->
            val events = ids[t.id]
            if (events == null) t else t.copy(events = t.events.filterNot { it.id in events })
        },ownedNotes=p.ownedNotes.filterNot{it.note.onEventId in ids[it.note.trackId].orEmpty()}) }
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
            checkClipRange(targetTrackId,start,end)
            val pair = noteEvents(channel, key, start, end, n.velocity)
            newEvents.addAll(pair)
            MidiNote(targetTrackId, pair[0].id, pair[1].id, channel, key, start, end, n.velocity)
        }
        transact{p->val candidate=p.copy(tracks=p.tracks.map{if(it.id==targetTrackId)t.copy(events=mergeNewNotes(t.events,newEvents))else it});verifyNotePairs(candidate,p.notes()+copies);candidate}
        return copies
    }

    /**
     * Paste a detached frame into matching destination rows as one undo step. The earliest
     * selected note is anchored to targetTick; targetKey, if given, anchors the lowest pitch.
     * Track row spacing and source MIDI channels are preserved, including cross-track note-offs.
     * Invalid rows/ranges or ambiguous note pairing fail before the project is committed.
     */
    fun pasteFrame(clipboard: MidiClipboard, targetTrackId: Long, targetTick: Long,
        targetKey: Int? = null, timeline:Boolean=false,ownerClipId:Long?=null): List<MidiNote> {
        return pasteFrame(project.planPaste(clipboard,targetTrackId,targetTick,targetKey,timeline,ownerClipId))
    }

    /** Commit only a plan made against this immutable snapshot. Cancel just discards the plan. */
    fun pasteFrame(plan:MidiPastePlan):List<MidiNote> {
        require(plan.snapshot === project){"Project changed; choose a paste position again"}
        if(plan.notes.isEmpty())return emptyList()
        val additions = HashMap<Long, MutableList<MidiEvent>>()
        val privateNotes=ArrayList<OwnedMidiNote>()
        val freeze=HashSet<Long>()
        val copies = plan.notes.map { note ->
            val e=note.entry;val onId=eventId();val offId=eventId()
            val n=MidiNote(note.onTrack,onId,offId,e.channel,note.pitch,note.start,note.end,e.velocity,note.offTrack)
            if(note.owner==null) {
                additions.getOrPut(n.trackId){ArrayList()}.add(MidiEvent(n.startTick,onId,MidiMessage.Channel(0x90 or n.channel,n.key,n.velocity)))
                additions.getOrPut(n.offTrackId){ArrayList()}.add(MidiEvent(n.endTick,offId,MidiMessage.Channel(e.offCommand or n.channel,n.key,e.releaseVelocity)))
            } else {
                privateNotes.add(OwnedMidiNote(n,e.offCommand,e.releaseVelocity,listOf(ClipNoteSpan(note.owner.id))))
                freeze.add(n.trackId)
            }
            n
        }
        transact { p ->
            val extra=freeze.filter{id->p.clipLayout.none{it.trackId==id}}.flatMap{p.clipsForTrack(it)}
            val candidate = p.copy(tracks = p.tracks.map { t ->
                val events = additions[t.id]
                if (events == null) t else t.copy(events = mergeNewNotes(t.events, events))
            },clipLayout=p.clipLayout+extra,ownedNotes=p.ownedNotes+privateNotes)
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
        val old = if ((1 until existing.size).any { existing[it].tick < existing[it - 1].tick })
            existing.sortedBy { it.tick } else existing
        val incoming = additions.sortedBy { it.tick }
        val result = ArrayList<MidiEvent>(existing.size + additions.size)
        var i = 0
        var j = 0
        while (i < old.size || j < incoming.size) {
            val nextOld = old.getOrNull(i)
            val nextNew = incoming.getOrNull(j)
            // Fast linear append of untouched events; only allocate groups on edited ticks.
            if (nextNew == null || (nextOld != null && nextOld.tick < nextNew.tick)) {
                result.add(old[i++]); continue
            }
            val tick = nextNew.tick
            val same = ArrayList<MidiEvent>()
            while (i < old.size && old[i].tick == tick) same.add(old[i++])
            val freshOns = mutableSetOf<Int>()
            while (j < incoming.size && incoming[j].tick == tick) {
                val e = incoming[j++]
                val m = e.message as? MidiMessage.Channel
                if (m == null) { same.add(e); continue }
                val key = m.channel * 128 + m.data1
                if (m.command == 0xb0) {
                    val index = same.indexOfFirst { prior ->
                        val q = prior.message as? MidiMessage.Channel
                        q != null && q.channel == m.channel && (q.isNoteOn || q.isNoteOff)
                    }
                    if (index >= 0) same.add(index, e) else same.add(e)
                } else if (m.isNoteOff && key !in freshOns) {
                    val index = same.indexOfFirst { prior ->
                        val q = prior.message as? MidiMessage.Channel
                        q != null && q.isNoteOn && q.channel == m.channel && q.data1 == m.data1
                    }
                    if (index >= 0) same.add(index, e) else same.add(e)
                } else {
                    same.add(e)
                    if (m.isNoteOn) freshOns.add(key)
                }
            }
            result.addAll(same)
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

    private fun backingPedalOwner(preferred:Long,channel:Int):Long {
        track(preferred)
        require(!project.hasRecordedPedal(channel)){"Recorded pedal stays attached to its take"}
        val lane=project.sustainTrackForChannel(channel)
        require(lane==null || project.clipLayout.none{it.trackId==lane}){"Edit the arranged pedal clip instead"}
        return requireNotNull(project.backingPedalTrackId(preferred,channel)){"Add a backing track for this channel first"}
    }

    /** Timeline CC64: preserve the imported point's raw row and event ID. An ambiguous
     * same-tick group is edited through the exact point list, never collapsed on insertion. */
    fun setBackingPedalPoint(preferredTrackId:Long,channel:Int,tick:Long,value:Int){
        require(tick in 0..0x0fffffffL && value in 0..127)
        val owner=backingPedalOwner(preferredTrackId,channel)
        val found=project.controlIndex.query(channel,64,tick,tick)
        require(found.size<=1){"Several pedal points occupy this tick; choose an exact point"}
        val point=found.singleOrNull()
        if(point!=null)moveControlPoint(point.trackId,point.event.id,tick,value)
        else {
            require(project.tracks.sumOf{it.events.size.toLong()}<MidiCodec.MAX_EVENTS){"MIDI event limit reached"}
            setControl(owner,channel,tick,64,value)
        }
    }

    /** In a pedal clip the editor uses private source coordinates. Recorded takes use
     * timeline coordinates, so a take at the same numerical tick is not an edit target. */
    fun setClipPedal(trackId:Long,clipId:Long,tick:Long,value:Int){
        val ch=requireNotNull(project.sustainChannelForTrack(trackId))
        val c=requireNotNull(project.clipsForTrack(trackId).firstOrNull{it.id==clipId})
        require(tick in c.sourceAt(c.startTick) until c.sourceAt(c.endTick) && value in 0..127)
        val found=project.controlIndex.query(ch,64,tick,tick).filterNot{project.isRecordedTake(it.trackId)}
        if(found.isEmpty()){setControl(trackId,ch,tick,64,value);return}
        val first=found.first()
        val ids=found.mapTo(HashSet()){it.event.id}
        transact{p->p.copy(tracks=p.tracks.map{t->
            if(t.events.none{it.id in ids})t else t.copy(events=t.events.mapNotNull{e->
                when{e.id==first.event.id->e.copy(message=MidiMessage.Channel(0xb0 or ch,64,value))
                    e.id in ids->null;else->e}
            })
        })}
    }

    /** Move one exact raw controller point. A different occupied tick is never overwritten. */
    fun moveControlPoint(trackId: Long, eventId: Long, newTick: Long, value: Int) {
        require(newTick >= 0 && value in 0..127)
        val t = track(trackId)
        val event = requireNotNull(t.eventById(eventId)) { "Controller point disappeared" }
        val m = event.message as? MidiMessage.Channel ?: throw IllegalArgumentException("Not a controller point")
        require(m.command == 0xb0) { "Not a controller point" }
        if (newTick != event.tick) require(project.controlIndex.query(m.channel, m.data1, newTick, newTick).isEmpty()) {
            "Another controller point occupies that tick"
        }
        val replacement = event.copy(tick = newTick, message = m.copy(data2 = value))
        val events = if (newTick == event.tick) t.events.map { if (it.id == eventId) replacement else it }
            else mergeNewNotes(t.events.filterNot { it.id == eventId }, listOf(replacement))
        replaceTrack(t.copy(events = events))
    }

    fun deleteControlPoint(trackId: Long, eventId: Long) {
        val e = requireNotNull(track(trackId).eventById(eventId)) { "Controller point disappeared" }
        require((e.message as? MidiMessage.Channel)?.command == 0xb0) { "Not a controller point" }
        deleteEvents(trackId, setOf(eventId))
    }

    /** Create a fresh, explicit pedal-down/up pair without rewriting adjacent half-pedal data. */
    fun insertSustainSpan(trackId: Long, channel: Int, startTick: Long, endTick: Long,
        onValue: Int = 127, offValue: Int = 0) {
        require(channel in 0..15 && startTick >= 0 && endTick > startTick)
        require(onValue in 64..127 && offValue in 0..63)
        require(endTick<=0x0fffffffL){"Sustain span exceeds MIDI time"}
        val owner=track(backingPedalOwner(trackId,channel))
        val index = project.controlIndex
        require(index.valueAt(channel, 64, startTick) < 64 &&
            index.query(channel, 64, startTick, endTick).isEmpty() &&
            index.query(channel, 121, startTick, endTick).isEmpty()) {
            "Sustain span overlaps existing pedal points; edit those points instead"
        }
        require(project.tracks.sumOf{it.events.size.toLong()}+2<=MidiCodec.MAX_EVENTS){"MIDI event limit reached"}
        // Both endpoints live on one raw backing row and commit in a single undo step.
        val pair=listOf(channelEvent(startTick,0xb0,channel,64,onValue),channelEvent(endTick,0xb0,channel,64,offValue))
        replaceTrack(owner.copy(events=mergeNewNotes(owner.events,pair)))
    }

    /** Allocate through the editor's monotonic ID pool (also after Undo), commit once. */
    internal fun appendPerformancePedal(lane:Long,channel:Int,points:List<Pair<Long,Int>>) {
        val owner=track(lane)
        val edges=points.map{(tick,value)->channelEvent(tick,0xb0,channel,64,value)}
        replaceTrack(owner.copy(events=mergeNewNotes(owner.events,edges)))
    }

    private fun verifiedHold(hold: SustainHold): SustainHold {
        val actualEnd = hold.actualEndTick
        val queryEnd = actualEnd ?: maxOf(project.durationTicks, checkedAdd(hold.actualStartTick, 1))
        val current = project.controlIndex.sustainHolds(hold.channel, hold.actualStartTick, queryEnd)
            .firstOrNull { it.startEvent == hold.startEvent }
        require(current != null && current.endEvent == hold.endEvent && current.points == hold.points) {
            "Sustain span changed; select it again"
        }
        return current
    }

    /**
     * Move a whole closed hold (including its held-value variations) or resize its boundaries.
     * A reset-controller release cannot be moved, and neighboring CC64/reset points are protected.
     */
    fun moveSustainHold(hold: SustainHold, newStartTick: Long, newEndTick: Long) {
        require(newStartTick >= 0 && newEndTick > newStartTick)
        val h = verifiedHold(hold)
        val end = requireNotNull(h.endEvent) { "Add a release point before moving an open sustain span" }
        val release = end.event.message as MidiMessage.Channel
        require(release.data1 == 64) { "This hold ends at Reset All Controllers; edit only its exact pedal points" }
        val oldStart = h.actualStartTick
        val oldEnd = end.event.tick
        val sameLength = newEndTick - newStartTick == oldEnd - oldStart
        val selected = (h.points + end).associateBy { it.event.id }
        val changes = HashMap<Long, Long>()
        h.points.forEachIndexed { i, point ->
            val tick = when {
                i == 0 -> newStartTick
                sameLength -> checkedAdd(newStartTick, point.event.tick - oldStart)
                else -> point.event.tick
            }
            require(tick in newStartTick until newEndTick) { "Resize would cross a held-value change" }
            changes[point.event.id] = tick
        }
        changes[end.event.id] = newEndTick
        val from = minOf(newStartTick, oldStart)
        val to = maxOf(newEndTick, oldEnd)
        val index = project.controlIndex
        val neighbors = index.query(h.channel, 64, from, to) + index.query(h.channel, 121, from, to)
        require(neighbors.none { it.event.id !in selected && it.event.tick in newStartTick..newEndTick }) {
            "Sustain span overlaps another pedal point"
        }
        // Preserve carry-in semantics when shifting the block into an existing held interval.
        require(index.sustainHolds(h.channel, newStartTick, newEndTick).none { it.startEvent.event.id != h.startEvent.event.id }) {
            "Sustain span overlaps another hold"
        }
        transact { p -> p.copy(tracks = p.tracks.map { t ->
            if (selected.values.none { it.trackId == t.id }) t else {
                val moved = t.events.mapNotNull { e -> changes[e.id]?.takeIf { it != e.tick }?.let { e.copy(tick = it) } }
                val movedIds = moved.mapTo(HashSet()) { it.id }
                t.copy(events = mergeNewNotes(t.events.filterNot { it.id in movedIds }, moved))
            }
        }) }
    }

    /** Remove held CC64 points; remove release only if it is redundant with preceding level. */
    fun deleteSustainHold(hold: SustainHold) {
        val h = verifiedHold(hold)
        val ids = h.points.mapTo(HashSet()) { it.event.id }
        val end = h.endEvent
        if (end != null) {
            val m = end.event.message as MidiMessage.Channel
            val prior = if (h.actualStartTick == 0L) 0 else project.controlIndex.valueAt(h.channel, 64, h.actualStartTick - 1)
            val sameTickNeighbors = project.controlIndex.query(h.channel, 64, h.actualStartTick, h.actualStartTick)
                .any { it.event.id !in ids }
            if (m.data1 == 64 && m.data2 == prior && !sameTickNeighbors) ids.add(end.event.id)
        }
        transact { p -> p.copy(tracks = p.tracks.map { t ->
            if (t.events.none { it.id in ids }) t else t.copy(events = t.events.filterNot { it.id in ids })
        }) }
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
        // A take is a separate automation owner. An ordinary channel control edit must not
        // convert its notes into pedal data or rewrite a projected take boundary.
        if(controller==64 && project.tracks.any{project.isRecordedTake(it.id) && channel in it.channelNumbers}){
            setBackingPedalPoint(trackId,channel,tick,value)
            return
        }
        replaceChannelAtTick(trackId, channel, tick,
            { it.command == 0xb0 && it.data1 == controller },
            listOf(channelEvent(tick, 0xb0, channel, controller, value)))
    }
    /** Direct bundled-preset selection, not a rewrite of imported later instrument automation. */
    fun setInitialGmInstrument(trackId:Long,channel:Int,program:Int){
        track(trackId);require(channel in 0..15 && program in 0..127)
        val plan=project.planInitialGmInstrument(trackId,channel,program)?:return
        val extra=plan.events.map{p->p.copy(event=p.event.copy(id=eventId()))}
        transact{it.applyGmPlan(plan,extra)}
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

    /** Add another note source on an existing channel, without a program change or a duplicate instrument. */
    fun addChannelTrack(name:String,channel:Int):Long = insertChannelRow(name,channel,false)
    fun ensureSustainTrack(channel:Int):Long {
        require(channel in 0..15)
        return project.sustainTrackForChannel(channel) ?: insertChannelRow("Sustain Pedal",channel,true)
    }
    private fun insertChannelRow(name:String,channel:Int,pedal:Boolean):Long {
        require(name.isNotBlank() && channel in 0..15)
        require(project.tracks.size < MidiCodec.MAX_TRACKS){"Track limit reached"}
        val id=trackId()
        val events=buildList{
            add(MidiEvent(0,eventId(),MidiMessage.Meta(0x03,midiText(name))))
            add(MidiEvent(0,eventId(),MidiMessage.Meta(0x20,listOf(channel))))
            if(pedal)add(MidiEvent(0,eventId(),MidiMessage.Meta(0x04,PEDAL_INSTRUMENT)))
            add(MidiEvent(0,eventId(),MidiMessage.Meta(0x2f,emptyList())))
        }
        val last=project.tracks.indexOfLast{channel in it.channelNumbers && (pedal || it.sustainRowChannel==null)}
        val row=MidiTrack(id,name,events)
        transact{p->p.copy(tracks=p.tracks.toMutableList().also{it.add(if(last<0)it.size else last+1,row)})}
        return id
    }
    fun addTrack(name: String, channel: Int, program: Int = project.channelStateAt(0)[channel].program): Long {
        require(name.isNotBlank() && channel in 0..15 && program in 0..127)
        require(project.tracks.size < MidiCodec.MAX_TRACKS) { "Track limit reached" }
        // A conductor's CC7/CC10 setup is not a reservation for a particular instrument.
        // Real note/explicitly addressed rows, banks and programs still share one patch per channel.
        val used = project.tracks.any { it.claimsInstrument(channel) }
        val authored = project.tracks.any { channel in it.arrangementChannels }
        val currentProgram = project.channelStateAt(0)[channel].program
        require(!authored || currentProgram == program) {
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
        transact { p ->
            val candidate=p.copy(tracks = p.tracks + MidiTrack(id, name, events))
            // An imported setup-only channel is still available for a first musical row.
            // Keep its imported patch when the requested program matches; otherwise treat
            // the explicit preset choice as an initial-GM edit, not a reset of future PCs.
            val plan=if(used && !authored && program!=currentProgram)
                candidate.planInitialGmInstrument(id,channel,program) else null
            if(plan==null)candidate else candidate.applyGmPlan(plan,plan.events.map{it.copy(event=it.event.copy(id=eventId()))})
        }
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
    /** Destructive instrument and row edits have distinct scopes and one undo snapshot. */
    fun deleteTrack(trackId:Long)=transact{it.withoutTrack(trackId,::trackId,::eventId)}
    fun deleteChannel(channel:Int)=transact{it.withoutChannel(channel,::eventId)}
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
        val changed=t.copy(events = t.events.map { e ->
            val m = e.message
            when {
                m is MidiMessage.Channel && m.channel == fromChannel ->
                    e.copy(message = m.copy(status = m.command or toChannel))
                m is MidiMessage.Meta && m.type == 0x20 && m.data == listOf(fromChannel) ->
                    e.copy(message = m.copy(data = listOf(toChannel)))
                else -> e
            }
        })
        transact{p->p.copy(tracks=p.tracks.map{if(it.id==trackId)changed else it},ownedNotes=p.ownedNotes.map{o->
            if(o.note.trackId==trackId && o.note.channel==fromChannel)o.copy(note=o.note.copy(channel=toChannel)) else o})}
    }
}
