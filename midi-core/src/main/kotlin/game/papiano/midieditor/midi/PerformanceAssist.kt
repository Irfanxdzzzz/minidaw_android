package game.papiano.midieditor.midi

import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Optional, deterministic edits. These are deliberately conservative suggestions, not a
 * reconstruction of a pianist's intent. See PERFORMANCE_ASSIST.md for sources and limits. */
private data class Attack(val tick:Long,val notes:List<MidiNote>) {
    val stop = notes.maxOf{it.endTick}
    val peak = notes.maxOf{it.velocity}
}

private fun attacks(notes:List<MidiNote>) = notes.groupBy{it.startTick}.entries
    .sortedBy{it.key}.map{Attack(it.key,it.value)}

/** Apply a mild arch only to dynamically flat passages. Group by exact onset and channel:
 * intentional rolls stay rolled, and the relative levels of notes in a chord never change.
 * Editing a shared/trimmed source note would also change another clip, so skip such notes. */
fun MidiEditor.autoVelocity(trackId:Long,clipId:Long,selection:Set<Long>):Int {
    val p=project
    val clip=requireNotNull(p.clipsForTrack(trackId).firstOrNull{it.id==clipId}){"Reopen the note clip."}
    // A split source (including private copied notes) can span two clips, even when the
    // local view clips it down to one clean-looking note. Never alter a hidden sibling.
    val ns=p.visibleClipNotes(trackId,clipId).mapNotNull{part->
        val n=p.noteIndex.byId(part.onEventId) ?: return@mapNotNull null
        n.takeIf{it.startTick==part.startTick && it.endTick==part.endTick &&
            (selection.isEmpty() || it.onEventId in selection)}
    }
    if(selection.isNotEmpty())require(ns.size==selection.size){"Selection crosses a clip boundary. Select whole notes in this clip."}
    require(ns.isNotEmpty()){"No whole notes in this clip."}
    val changes=HashMap<Long,Int>()
    for(lane in ns.groupBy{it.channel}.values){
        val groups=attacks(lane)
        var left=0
        var liveUntil=groups.first().stop
        fun phrase(right:Int) {
            val count=right-left
            if(count<2)return
            // Existing differences between attack peaks are treated as authored dynamics.
            // Re-running on our own output is a no-op, not another layer of gain.
            if((left+1 until right).any{groups[it].peak!=groups[left].peak})return
            val first=groups[left].tick
            val duration=(groups[right-1].tick-first).toDouble()
            for(i in left until right){
                val g=groups[i]
                val pos=(g.tick-first)/duration
                val requested=if(count==2){if(i==left)0 else -3}
                    else (6.0*4*pos*(1-pos)-3*pos).roundToInt()
                // Clamp the whole chord, not its members independently.
                val delta=requested.coerceIn(1-g.notes.minOf{it.velocity},127-g.peak)
                if(delta!=0)g.notes.forEach{changes[it.onEventId]=it.velocity+delta}
            }
        }
        for(i in 1 until groups.size){
            val g=groups[i]
            val release=clip.timelineAt(liveUntil)
            // A quarter-note of silence, capped at 600ms, starts another local phrase.
            if(g.tick-liveUntil>=p.ppq ||
                (g.tick>liveUntil && p.microsAtTick(clip.timelineAt(g.tick))-p.microsAtTick(release)>=600_000)){
                phrase(i);left=i;liveUntil=g.stop
            }else liveUntil=maxOf(liveUntil,g.stop)
        }
        phrase(groups.size)
    }
    if(changes.isNotEmpty())editNotes(ns.filter{it.onEventId in changes}){n->n.copy(velocity=changes.getValue(n.onEventId))}
    return changes.size
}

private data class Hold(val down:Long,val up:Long)

/** Suggest binary CC64 for the entire channel, using audible (not hidden source) notes.
 * Existing raw CC64, including imported half-pedal/recorded/trimmed material, is protected.
 * All generated edges belong to the one canonical pedal row and form ONE undo step. */
fun MidiEditor.autoSustain(channel:Int):Int {
    val p=project
    require(channel in 0..15)
    require(!p.controlIndex.hasController(channel,64)){"Existing pedal kept. Delete the pedal data first only if you want to replace it."}
    val lane=requireNotNull(p.sustainTrackForChannel(channel)){"Add a sustain row for this channel first."}
    require(channel!=9){"Auto Sustain is not applied to the GM percussion channel."}
    val row=p.tracks.first{it.id==lane}
    require(p.addressedPorts(channel).all{it==0} && row.events.none{e->
        val m=e.message as? MidiMessage.Meta
        m?.type==0x21 && m.data!=listOf(0)
    }){"Auto Sustain cannot safely route this MIDI port. Original data kept."}
    // Avoid invalidating FF20 ownership of unknown meta/SysEx after a new channel message.
    require(row.events.all{e->when(val m=e.message){
        is MidiMessage.Meta->m.type in listOf(3,4,0x20,0x21,0x2f)
        is MidiMessage.Channel->true
        else->false
    }}){"Pedal row contains additional metadata. Original data kept."}
    val audible=p.playbackView()
    val ns=audible.notes().filter{it.channel==channel && it.endTick>it.startTick}
    require(ns.isNotEmpty()){"This channel has no audible notes."}
    require(ns.all{it.endTick<=MAX_TICK}){"This channel exceeds the supported pedal timeline."}
    val groups=attacks(ns)
    val breaks=audible.tracks.asSequence().flatMap{it.events.asSequence()}.mapNotNull{e->
        val m=e.message as? MidiMessage.Channel
        if(m!=null && m.channel==channel && (m.command==0xc0 ||
            m.command==0xb0 && (m.data1==0 || m.data1==32 || m.data1==120 || m.data1==121 || m.data1==123)))e.tick else null
    }.distinct().sorted().toList()
    val holds=ArrayList<Hold>()
    // Pair short legato gaps only. At a new attack release the previous harmony, then
    // re-engage shortly afterwards rather than blending adjacent chords. Clear underlying
    // long-held pitches still sounding on their own keys do not imply a new pedal press.
    for((i,g) in groups.withIndex()){
        val next=groups.getOrNull(i+1)?.tick
        val startUs=audible.microsAtTick(g.tick)
        val stopUs=audible.microsAtTick(g.stop)
        val quarterUs=(60_000_000.0/audible.bpmAt(g.tick)).roundToLong()
        val boundedDelay=(quarterUs/24L).coerceIn(8_000L,30_000L)
        val down=maxOf(g.tick+1,audible.tickAtMicros(startUs+boundedDelay))
        val nextUs=next?.let(audible::microsAtTick)
        val gap=if(nextUs!=null)nextUs-stopUs else Long.MAX_VALUE
        val near=next!=null && gap<=(quarterUs/6L).coerceIn(20_000L,100_000L) &&
            // Do not lengthen a deliberately detached short note into the following attack.
            (gap<=0 || (stopUs-startUs)>=2*gap)
        // If there is no new attack soon, only pedal an overlapping chord with staggered
        // releases (useful resonance); never manufacture a long tail across a rest.
        val staggeredChord=g.notes.size>=2 && g.notes.minOf{it.endTick}<g.stop
        if(!near&&!staggeredChord)continue
        val up=if(near)next!! else minOf(g.stop,next?:g.stop)
        if(down>=minOf(g.stop,up) || up>MAX_TICK)continue
        // Channel-mode messages and explicit patch changes are musical boundaries. Do not
        // keep a pedal through them and leak resonance into another instrument.
        val firstBreak=breaks.binarySearch(down).let{if(it<0)-it-1 else it}
        if(firstBreak<breaks.size && breaks[firstBreak]<=up)continue
        holds+=Hold(down,up)
    }
    require(holds.isNotEmpty()){"No connected notes to pedal; rests and detached attacks were kept."}
    val explicit=p.clipLayout.any{it.trackId==lane}
    val windows=if(explicit)p.clipsForTrack(lane).sortedBy{it.startTick} else emptyList()
    val owners=ArrayList<Hold>()
    // Project each candidate into independent visible source windows without touching
    // hidden slots or other lane geometry. Both raw edges stay inside their owner's window.
    if(!explicit)owners.addAll(holds) else {
        var start=0
        for(c in windows){
            val lo=maxOf(c.startTick,c.timelineAt(c.sourceStart))
            val hi=minOf(c.endTick,c.timelineAt(c.sourceEnd))
            if(hi<=lo)continue
            while(start<holds.size && holds[start].up<=lo)start++
            var j=start
            while(j<holds.size && holds[j].down<hi){
                val h=holds[j++];val a=maxOf(lo,h.down);val b=minOf(hi-1,h.up)
                if(a<b)owners+=Hold(c.sourceAt(a),c.sourceAt(b))
            }
        }
    }
    require(owners.isNotEmpty()){"No connected notes inside the visible pedal clips."}
    require(p.tracks.sumOf{it.events.size.toLong()}+p.ownedNotes.size*2L+owners.size*2L<=MidiCodec.MAX_EVENTS){"MIDI event limit reached."}
    appendPerformancePedal(lane,channel,owners.flatMap{listOf(it.down to 127,it.up to 0)})
    return owners.size
}
