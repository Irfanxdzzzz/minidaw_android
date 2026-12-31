package game.papiano.midieditor.midi

/** Apply take-local pedal events only at the public playback/export boundary. Keep backing
 * events in private source: a take overrides an exact collision while audible, not forever.
 * Notes and non-pedal channel setup have already been arranged in [flat]. */
internal fun projectRecordedPedal(source:MidiProject, flat:MidiProject, layout:Map<Long,List<MidiClip>>,
                                  fresh:()->Long):MidiProject {
    val takes=layout.keys.filterTo(HashSet()){source.isRecordedTake(it)}
    if(takes.isEmpty())return flat
    data class At(val ch:Int,val tick:Long)
    data class Point(val track:Long,val event:MidiEvent,val order:Int)
    data class Edge(val ch:Int,val tick:Long,val owner:Long)
    val replace=HashMap<At,Point>()
    val ends=ArrayList<Edge>()
    val affected=HashSet<Long>()
    val remove=HashSet<Long>()
    val index=source.tracks.mapIndexed{i,t->t.id to i}.toMap()

    for(t in source.tracks){
        if(t.id !in takes)continue
        val points=t.orderedEvents.filter{e-> val m=e.message as? MidiMessage.Channel;m?.command==0xb0 && m.data1==64}
        if(points.isEmpty())continue
        affected.add(t.id)
        remove.addAll(points.map{it.id})
        val clips=layout.getValue(t.id).sortedBy{it.startTick}
        for((ch,pts) in points.groupBy{(it.message as MidiMessage.Channel).channel}){
            fun lower(tick:Long):Int {
                var lo=0;var hi=pts.size
                while(lo<hi){val m=(lo+hi) ushr 1;if(pts[m].tick<tick)lo=m+1 else hi=m}
                return lo
            }
            fun put(e:MidiEvent){
                val k=At(ch,e.tick);val point=Point(t.id,e,index.getValue(t.id))
                if((replace[k]?.order?:-1)<=point.order)replace[k]=point
            }
            // A note clip can now include silent padding outside its raw source ownership.
            // Pedal carry/release follow the actual take slice, not the padded rectangle.
            fun start(c:MidiClip)=maxOf(c.sourceStart,c.sourceAt(c.startTick))
            fun end(c:MidiClip)=minOf(c.sourceEnd,c.sourceAt(c.endTick))
            fun continuous(left:MidiClip?,right:MidiClip?)=left!=null && right!=null &&
                left.offset==right.offset && left.automationOrigin==right.automationOrigin &&
                start(left)<end(left) && end(left)==start(right) && start(right)<end(right)
            for((i,c) in clips.withIndex()){
                val a=start(c);val b=end(c)
                if(a>=b)continue
                val from=lower(a);val to=lower(b)
                val before=pts.getOrNull(from-1)
                if(!continuous(clips.getOrNull(i-1),c) && before!=null && before.tick>=c.automationOrigin &&
                    (from==pts.size || pts[from].tick!=a)){
                    val m=before.message as MidiMessage.Channel
                    if(m.data2>=64 && source.controlIndex.query(ch,121,before.tick,a-1).isEmpty())
                        put(MidiEvent(c.timelineAt(a),fresh(),m))
                }
                for(j in from until to){val e=pts[j];put(e.copy(tick=c.timelineAt(e.tick)))}
                // A performance's pedal-up may have the exact stop tick, just like note-off.
                // Do not consume the right slice's first point when splitting on that tick.
                val atEnd=pts.getOrNull(to)
                if(atEnd!=null && atEnd.tick==b && b<c.sourceEnd && (atEnd.message as MidiMessage.Channel).data2<64){
                    put(atEnd.copy(tick=c.timelineAt(b)))
                }
                if(!continuous(c,clips.getOrNull(i+1)))ends.add(Edge(ch,c.timelineAt(b),t.id))
            }
        }
    }
    if(affected.isEmpty())return flat

    val additions=HashMap<Long,MutableList<MidiEvent>>()
    fun add(id:Long,e:MidiEvent){additions.getOrPut(id){ArrayList()}.add(e);affected.add(id)}
    // Keep a backing event's in-track slot, not just its track ID: PPQ-equal notes, controller
    // resets, and existing source order are meaningful. It is changed only in this projection.
    val substitute=HashMap<Long,MidiEvent>()
    val ownerById=HashMap<Long,Long>()
    for(t in flat.tracks){
        if(t.id in takes)continue
        for(e in t.orderedEvents){
            val m=e.message as? MidiMessage.Channel ?:continue
            if(m.command!=0xb0 || m.data1!=64)continue
            val p=replace[At(m.channel,e.tick)]?:continue
            if(p.event.id !in ownerById){substitute[e.id]=e.copy(message=p.event.message);ownerById[p.event.id]=p.track}
            else remove.add(e.id)
            affected.add(t.id)
        }
    }
    for(p in replace.values){
        if(p.event.id !in ownerById)add(p.track,p.event)
    }
    // Synthesize a release at a trimmed/ended take only while it still owns the held pedal.
    // A backing pedal or CC121 later in time wins. A held backing pedal is restored, not cut.
    data class State(val tick:Long,val row:Int,val slot:Long,val owner:Long?,val value:Int,
                     val reset:Boolean=false,val hidden:Boolean=false,val end:Boolean=false)
    val order=flat.tracks.mapIndexed{i,t->t.id to i}.toMap()
    val states=Array(16){ArrayList<State>()}
    for(t in flat.tracks){
        val r=order.getValue(t.id)
        t.orderedEvents.forEachIndexed{pos,e->
            val m=e.message as? MidiMessage.Channel ?:return@forEachIndexed
            if(m.command!=0xb0)return@forEachIndexed
            val slot=pos*2L
            if(m.data1==121){
                states[m.channel].add(State(e.tick,r,slot,null,0,reset=true))
            }else if(m.data1==64 && t.id !in takes){
                val substituted=substitute[e.id]
                states[m.channel].add(State(e.tick,r,slot,null,m.data2,hidden=e.id in remove || substituted!=null))
                if(substituted!=null){
                    val take=replace.getValue(At(m.channel,e.tick))
                    states[m.channel].add(State(e.tick,r,slot+1,take.track,(substituted.message as MidiMessage.Channel).data2))
                }
            }
        }
    }
    for((k,p) in replace)if(p.event.id !in ownerById)
        states[k.ch].add(State(k.tick,order.getValue(p.track),-1,p.track,(p.event.message as MidiMessage.Channel).data2))
    for(e in ends)states[e.ch].add(State(e.tick,Int.MAX_VALUE,Long.MAX_VALUE,e.owner,0,end=true))
    for((ch,lane) in states.withIndex()){
        var active:Long?=null;var value=0
        // Latest still-live controller also covers overlapping takes on the same channel.
        val layers=HashMap<Long?,Pair<Int,Int>>()
        lane.sortWith(compareBy<State>{it.tick}.thenBy{it.row}.thenBy{it.slot})
        for((seq,s) in lane.withIndex())when{
            s.end->{
                layers.remove(s.owner)
                if(active==s.owner && value>=64){
                    val restore=layers.maxByOrNull{it.value.first}
                    val v=restore?.value?.second?:0
                    // A real held event on a zero-margin endpoint is representable only up to
                    // this edge. Emit a guard unless a real OFF/reset/other owner already won.
                    if(value!=v)add(s.owner!!,MidiEvent(s.tick,fresh(),MidiMessage.Channel(0xb0 or ch,64,v)))
                    value=v;active=restore?.key
                }else if(active==s.owner)active=null
            }
            s.reset->{layers.clear();active=null;value=0}
            else->{
                layers[s.owner]=seq to s.value
                if(!s.hidden){active=s.owner;value=s.value}
            }
        }
    }
    return flat.copy(tracks=flat.tracks.map{t->
        if(t.id !in affected)t else {
            val events=t.events.asSequence().filterNot{it.id in remove}.map{substitute[it.id]?:it}.toMutableList()
            val extra=additions[t.id].orEmpty()
            // Place take automation before note attacks/releases at the same tick.
            val newIds=extra.mapTo(HashSet()){it.id}
            events.addAll(extra)
            val ordered=events.sortedWith(compareBy<MidiEvent>{it.tick}.thenBy{if(it.id in newIds)0 else 1})
            t.copy(events=ordered)
        }
    })
}
