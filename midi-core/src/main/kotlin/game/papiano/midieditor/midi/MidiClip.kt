package game.papiano.midieditor.midi

import java.util.concurrent.ConcurrentHashMap

/** Non-destructive, half-open source ownership and visible timeline window. Source CC,
 * program, tempo and meter are channel/song data and stay at their original ticks. */
data class MidiClip(val id:Long,val trackId:Long,val sourceStart:Long,val sourceEnd:Long,
    val startTick:Long,val endTick:Long,val offset:Long=0L) {
    init {
        require(id>=0 && trackId>=0 && sourceStart>=0 && sourceEnd>=sourceStart){"Invalid clip source"}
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
    val time=row.sortedBy{it.startTick}
    require((1 until time.size).all{time[it-1].endTick<=time[it].startTick}){"Clips on the same track cannot overlap"}
    val src=row.filter{it.sourceEnd>it.sourceStart}.sortedBy{it.sourceStart}
    require((1 until src.size).all{src[it-1].sourceEnd<=src[it].sourceStart}){"Clip sources overlap"}
}

internal class ClipArrangement(private val project:MidiProject) {
    private val explicit=project.clipLayout.groupBy{it.trackId}
    private val defaults=ConcurrentHashMap<Long,List<MidiClip>>()
    fun clipsFor(id:Long):List<MidiClip> = explicit[id] ?: defaults.computeIfAbsent(id) {
        val ns=project.noteIndex.notesForTrack(id)
        if(ns.isEmpty())return@computeIfAbsent emptyList()
        val bounds=ArrayList<Pair<Long,Long>>()
        var start=ns.first().startTick;var end=start
        val gap=project.ppq*4L
        for(n in ns){
            if(n.startTick>=end && n.startTick-end>=gap){bounds.add(start to maxOf(end,shiftTick(start,1)));start=n.startTick;end=start}
            end=maxOf(end,n.endTick)
        }
        bounds.add(start to maxOf(end,shiftTick(start,1),project.tracks.first{it.id==id}.summary.endTick))
        bounds.mapIndexed{i,(a,b)->MidiClip(i.toLong(),id,if(i==0)0L else a,
            bounds.getOrNull(i+1)?.first?:Long.MAX_VALUE,a,b)}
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

    /** Materialize only at the playback/export boundary. Crossing source notes are intersected
     * with both source gates, then contiguous slices of the same note are rejoined when possible:
     * an untouched split makes no new attack, while moving one part creates independent events. */
    fun render():MidiProject {
        if(explicit.isEmpty())return project
        val bySource=explicit.mapValues{(_,row)->row.filter{it.sourceEnd>it.sourceStart}.sortedBy{it.sourceStart}}
        val changed=HashMap<Long,MutableSet<Long>>()
        val added=HashMap<Long,MutableList<MidiEvent>>()
        val releaseIds=HashSet<Long>()
        val expected=ArrayList<MidiNote>()
        var last=project.maxEventId
        fun fresh():Long { last=Math.addExact(last,1);return last }
        fun add(track:Long,event:MidiEvent){added.getOrPut(track){ArrayList()}.add(event)}
        for((track,row) in bySource){
            for(n in project.noteIndex.notesForTrack(track)){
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
                if(pieces.size==1 && pieces[0][0]==n.startTick && pieces[0][1]==n.endTick){expected.add(n);if(n.endTick>n.startTick)releaseIds.add(n.offEventId);continue}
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
        expected.addAll(project.notes().filter{it.trackId !in bySource})
        val out=project.tracks.map{t->
            val removed=changed[t.id]
            val events=if(removed==null)t.events else t.events.filterNot{it.id in removed}
            // Save actual clip length including extended silence in the standard EOT timestamp.
            val declared=explicit[t.id]?.maxOfOrNull{it.endTick}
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
        val rendered=project.copy(tracks=out,clipLayout=emptyList())
        val actual=rendered.notes().associateBy{it.onEventId}
        require(actual.size==expected.size && expected.all{actual[it.onEventId]==it}){"Clip edit would create ambiguous MIDI note pairing"}
        return rendered
    }
}
