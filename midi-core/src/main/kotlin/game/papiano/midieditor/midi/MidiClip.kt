package game.papiano.midieditor.midi

import java.util.concurrent.ConcurrentHashMap

/** Non-destructive, half-open source ownership and visible timeline window. Source CC,
 * program, tempo and meter are channel/song data and stay at their original ticks. */
data class MidiClip(val id:Long,val trackId:Long,val sourceStart:Long,val sourceEnd:Long,
    val startTick:Long,val endTick:Long,val offset:Long=0L,val automationOrigin:Long=sourceStart,val deleted:Boolean=false,val pedalOwner:Boolean=false) {
    init {
        require(id>=0 && trackId>=0 && sourceStart>=0 && sourceEnd>=sourceStart){"Invalid clip source"}
        require(automationOrigin in 0..sourceStart){"Invalid automation origin"}
        require(startTick>=0 && endTick>startTick && offset!=Long.MIN_VALUE){"Clip needs positive length"}
    }
    fun sourceAt(tick:Long):Long=shiftTick(tick,-offset)
    fun timelineAt(tick:Long):Long=shiftTick(tick,offset)
}
internal fun shiftTick(t:Long,d:Long):Long = when {
    d>0 && t>Long.MAX_VALUE-d -> Long.MAX_VALUE
    d<0 && t< -d -> 0L
    else -> t+d
}
internal fun validateClips(row:List<MidiClip>){
    require(row.size<=65536 && row.map{it.id}.toSet().size==row.size){"Invalid clip IDs"}
    val time=row.filterNot{it.deleted}.sortedBy{it.startTick}
    require((1 until time.size).all{time[it-1].endTick<=time[it].startTick}){"Clips on the same track cannot overlap"}
    val src=row.filter{it.sourceEnd>it.sourceStart}.sortedBy{it.sourceStart}
    require((1 until src.size).all{src[it-1].sourceEnd<=src[it].sourceStart}){"Clip sources overlap"}
}

internal class ClipArrangement(private val project:MidiProject) {
    private val explicit=project.clipLayout.groupBy{it.trackId}.mapValues{(_,r)->r.filterNot{it.deleted}}
    private val defaults=ConcurrentHashMap<Long,List<MidiClip>>()
    fun clipsFor(id:Long):List<MidiClip> = if(project.pedalLaneForTrack(id)?.let{it!=id}==true) emptyList() else explicit[id] ?: defaults.computeIfAbsent(id) {
        val pedal=project.sustainChannelForTrack(id)?.takeIf{project.sustainTrackForChannel(it)==id}
        if(pedal!=null){
            val points=project.controlIndex.query(pedal,64,0,Long.MAX_VALUE).filterNot{project.isRecordedTake(it.trackId)}
            if(points.isEmpty())return@computeIfAbsent emptyList()
            val a=points.first().event.tick
            val b=maxOf(shiftTick(points.last().event.tick,1),project.tracks.first{it.id==id}.summary.endTick)
            return@computeIfAbsent listOf(MidiClip(0,id,0,Long.MAX_VALUE,a,b))
        }
        val ns=project.noteIndex.notesForTrack(id)
        // A public SMF has no private clip layout. A recognized recorded take can start
        // with pedal before its first note (or contain pedal only); never drop that prefix.
        if(project.isRecordedTake(id)){
            val t=project.tracks.first{it.id==id}
            val controls=t.orderedEvents.filter{(it.message as? MidiMessage.Channel)?.let{m->m.command==0xb0 && m.data1==64}==true}
            val start=listOfNotNull(ns.firstOrNull()?.startTick,controls.firstOrNull()?.tick).minOrNull()
                ?:return@computeIfAbsent emptyList()
            return@computeIfAbsent listOf(MidiClip(0,id,0,Long.MAX_VALUE,start,
                maxOf(shiftTick(start,1),t.summary.endTick,ns.maxOfOrNull{it.endTick}?:0L)))
        }
        if(ns.isEmpty())return@computeIfAbsent emptyList()
        // SMF stores events, not arrangement clip boundaries. A long rest, tempo/meter
        // change, marker or pedal release is not evidence that the performer cut the track.
        // Retain one editable window; explicit private clip layouts take precedence above.
        val start=ns.first().startTick
        // A matching release may belong to another MTrk, after this track's own EOT.
        // Even an instantaneous final attack must lie *inside* the half-open window
        // after an explicit split, rather than being dropped from playback/export.
        val end=maxOf(shiftTick(ns.last().startTick,1),ns.maxOf{it.endTick},project.tracks.first{it.id==id}.summary.endTick)
        listOf(MidiClip(0,id,0,Long.MAX_VALUE,start,end))
    }
    fun toSource(id:Long,tick:Long):Long {
        val row=explicit[id]?:return tick
        val clip=row.firstOrNull{tick>=it.startTick && tick<it.endTick} ?: row.firstOrNull{tick==it.endTick}
        return clip?.sourceAt(tick)?:tick
    }
    fun toTimeline(id:Long,tick:Long):Long {
        val row=explicit[id]?:return tick
        return row.firstOrNull{tick>=it.sourceStart&&tick<it.sourceEnd}?.timelineAt(tick)?:tick
    }

    private val sourceRows by lazy { explicit.mapValues{(_,row)->row.filter{it.sourceEnd>it.sourceStart}.sortedBy{it.sourceStart}} }
    fun wholeClip(n:MidiNote):MidiClip? {
        val row=sourceRows[n.trackId]?:return null
        var lo=0;var hi=row.size
        while(lo<hi){val m=(lo+hi) ushr 1;if(row[m].sourceEnd<=n.startTick)lo=m+1 else hi=m}
        val c=row.getOrNull(lo)?:return null
        val a=maxOf(c.sourceStart,c.sourceAt(c.startTick));val b=minOf(c.sourceEnd,c.sourceAt(c.endTick))
        return c.takeIf{n.startTick>=a && n.startTick<b && n.endTick<=b}
    }
    /** One timing oracle for both SMF rendering and arrangement copy. The raw note IDs are
     * retained as provenance for every visible slice, including cross-row release encoding. */
    fun visibleParts(n:MidiNote):List<MidiNote>{
        val row=sourceRows[n.trackId]?:return listOf(n)
        return notePieces(n,row).map{n.copy(startTick=it[0],endTick=it[1])}
    }
    private fun notePieces(n:MidiNote,row:List<MidiClip>):List<LongArray>{
        var lo=0;var hi=row.size
        while(lo<hi){val m=(lo+hi) ushr 1;if(row[m].sourceEnd<=n.startTick)lo=m+1 else hi=m}
        val pieces=ArrayList<LongArray>(1)
        var i=lo
        while(i<row.size){
            val c=row[i++]
            if(c.sourceStart>n.endTick || (c.sourceStart==n.endTick && n.endTick!=n.startTick))break
            val a=maxOf(n.startTick,c.sourceStart,c.sourceAt(c.startTick))
            val b=minOf(n.endTick,c.sourceEnd,c.sourceAt(c.endTick))
            if(a<b || (n.startTick==n.endTick && a==b && a==n.startTick && c.timelineAt(a) in c.startTick until c.endTick)){
                val x=c.timelineAt(a);val y=c.timelineAt(b)
                val prev=pieces.lastOrNull()
                if(prev!=null && prev[1]==x && prev[2]==a && prev[3]==c.offset){
                    prev[1]=y;prev[2]=b
                }else pieces.add(longArrayOf(x,y,b,c.offset))
            }
        }
        return pieces
    }

    /** Materialize only at the playback/export boundary. Crossing source notes are intersected
     * with both source gates, then contiguous slices of the same note are rejoined when possible:
     * an untouched split makes no new attack, while moving one part creates independent events. */
    fun render():MidiProject {
        if(explicit.isEmpty())return project
        val bySource=sourceRows
        val changed=HashMap<Long,MutableSet<Long>>()
        val added=HashMap<Long,MutableList<MidiEvent>>()
        val releaseIds=HashSet<Long>()
        val expected=ArrayList<MidiNote>()
        var last=project.maxEventId
        fun fresh():Long { last=Math.addExact(last,1);return last }
        fun add(track:Long,event:MidiEvent){added.getOrPut(track){ArrayList()}.add(event)}
        for((track,row) in bySource){
            for(n in project.noteIndex.notesForTrack(track)){
                val pieces=project.ownedByOn[n.onEventId]?.pieces(project.clipsByKey) ?: notePieces(n,row)
                if(n.onEventId !in project.ownedByOn && pieces.size==1 && pieces[0][0]==n.startTick && pieces[0][1]==n.endTick){expected.add(n);if(n.endTick>n.startTick)releaseIds.add(n.offEventId);continue}
                changed.getOrPut(track){HashSet()}.add(n.onEventId)
                changed.getOrPut(n.offTrackId){HashSet()}.add(n.offEventId)
                val on=checkNotNull(project.eventById(track,n.onEventId));val off=checkNotNull(project.eventById(n.offTrackId,n.offEventId))
                for((j,s) in pieces.withIndex()){
                    val attack=on.copy(tick=s[0],id=if(j==0)on.id else fresh())
                    val release=off.copy(tick=s[1],id=if(j==0)off.id else fresh())
                    add(track,attack);add(n.offTrackId,release)
                    expected.add(n.copy(onEventId=attack.id,offEventId=release.id,startTick=s[0],endTick=s[1]))
                    if(s[1]>s[0])releaseIds.add(release.id)
                }
            }
        }
        // Channel automation owns its source CC64s, not notes/programs/other controllers.
        // Keep original track/ID for MIDI interoperability. A recorded take keeps its own
        // timeline performance: future takes must not disappear into a trimmed source window.
        for((tid,row) in explicit){
            val ch=project.sustainChannelForTrack(tid)?:continue
            if(project.sustainTrackForChannel(ch)!=tid)continue
            val points=project.controlIndex.query(ch,64,0,Long.MAX_VALUE).filterNot{project.isRecordedTake(it.trackId)}
            fun bound(t:Long):Int{
                var lo=0;var hi=points.size
                while(lo<hi){val m=(lo+hi) ushr 1;if(points[m].event.tick<t)lo=m+1 else hi=m}
                return lo
            }
            for(p in points)changed.getOrPut(p.trackId){HashSet()}.add(p.event.id)
            fun gate(t:Long,v:Int){add(tid,MidiEvent(t,fresh(),MidiMessage.Channel(0xb0 or ch,64,v)))}
            val clips=row.sortedBy{it.startTick}
            var emitted=0
            var end=-1L
            var previousClip:MidiClip?=null
            var lastPedalTick=-1L
            fun releaseAt(t:Long){
                if(emitted>=64 && (lastPedalTick<0 || project.controlIndex.query(ch,121,shiftTick(lastPedalTick,1),t).isEmpty()))gate(t,0)
            }
            for(c in clips){
                val a=maxOf(c.sourceStart,c.sourceAt(c.startTick))
                val b=minOf(c.sourceEnd,c.sourceAt(c.endTick))
                val lo=bound(a);val hi=bound(b)
                val previous=points.getOrNull(lo-1)
                val carry=if(previous!=null && previous.event.tick>=c.automationOrigin &&
                    (a==0L || project.controlIndex.query(ch,121,previous.event.tick,a-1).isEmpty()))
                    (previous.event.message as MidiMessage.Channel).data2 else 0
                if(end>=0 && end<c.startTick){releaseAt(end);emitted=0}
                // Adjacent split does not introduce an off/on pulse; a trimmed/moved right
                // half restores the held (including half-pedal) value at its independent start.
                val continuous=previousClip?.let{it.endTick==c.startTick && it.offset==c.offset &&
                    it.sourceAt(it.endTick)==a && it.automationOrigin==c.automationOrigin}==true
                if(!continuous && (lo>=hi || points[lo].event.tick!=a) && carry!=emitted){gate(c.startTick,carry);emitted=carry;lastPedalTick=c.startTick}
                for(i in lo until hi){
                    val p=points[i];val e=p.event
                    val destination=c.timelineAt(e.tick)
                    if(destination==e.tick)changed[p.trackId]?.remove(e.id)
                    else add(p.trackId,e.copy(tick=destination))
                    emitted=(e.message as MidiMessage.Channel).data2;lastPedalTick=destination
                }
                end=c.endTick;previousClip=c
            }
            if(end>=0)releaseAt(end)
        }
        expected.addAll(project.notes().filter{it.trackId !in bySource})
        // Freezing inferred geometry to park a note is not an edit of the imported
        // track's EOT. In Type 1 the actual release can be in a later/other track.
        val implicitSource by lazy { project.copy(clipLayout=emptyList(),ownedNotes=emptyList()) }
        val out=project.tracks.map{t->
            val removed=changed[t.id]
            val events=if(removed==null)t.events else t.events.filterNot{it.id in removed}
            // Save actual clip length including extended silence in the standard EOT timestamp.
            val declared=explicit[t.id]?.let{r->r.maxOfOrNull{it.endTick}?:0L}?.takeUnless{end->
                if(end<=t.summary.endTick)false else {
                    // A final cross-track release (or zero-length attack at EOT) can make the
                    // editable window longer than this MTrk. Splitting that window is not an
                    // instruction to extend the physical source track. A moved/resized right
                    // edge, by contrast, must still materialize its new duration.
                    val tail=explicit.getValue(t.id).maxByOrNull{it.endTick}
                    val original=implicitSource.clipsForTrack(t.id).singleOrNull()
                    tail!=null && original!=null && tail.offset==original.offset &&
                        tail.sourceEnd==original.sourceEnd && tail.endTick==original.endTick
                }
            }
            val merged=events.filterNot{declared!=null && (it.message as? MidiMessage.Meta)?.type==0x2f}.toMutableList()
            merged.addAll(added[t.id].orEmpty())
            if(declared!=null)merged.add(MidiEvent(maxOf(declared,merged.maxOfOrNull{it.tick}?:0L),fresh(),MidiMessage.Meta(0x2f,emptyList())))
            if(declared==null&&removed==null)t else t.copy(events=merged.sortedBy{it.tick}.let{ordered->
                // Only changed boundaries are reordered: positive-duration old release before
                // a new attack of the same key, retaining zero-length and unrelated order.
                val editedTicks=added[t.id].orEmpty().mapTo(HashSet()){it.tick}
                val result=ArrayList<MidiEvent>(ordered.size)
                var i=0
                while(i<ordered.size){
                    if(ordered[i].tick !in editedTicks){result.add(ordered[i++]);continue}
                    val tick=ordered[i].tick;val group=ArrayList<MidiEvent>()
                    while(i<ordered.size && ordered[i].tick==tick){
                        val e=ordered[i++];val m=e.message as? MidiMessage.Channel
                        val at=if(e.id in releaseIds && m!=null)group.indexOfFirst{q->
                            val note=q.message as? MidiMessage.Channel
                            note?.isNoteOn==true && note.channel==m.channel && note.data1==m.data1
                        }else -1
                        if(at<0)group.add(e)else group.add(at,e)
                    }
                    result.addAll(group)
                };result
            })
        }
        val flat=project.copy(tracks=out,clipLayout=emptyList(),ownedNotes=emptyList())
        val rendered=projectRecordedPedal(project,flat,explicit,::fresh)
        val actual=rendered.notes().associateBy{it.onEventId}
        require(actual.size==expected.size && expected.all{actual[it.onEventId]==it}){"Clip edit would create ambiguous MIDI note pairing"}
        return rendered
    }
}
