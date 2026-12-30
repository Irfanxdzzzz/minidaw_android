package game.papiano.midieditor.editor

import game.papiano.midieditor.midi.MidiClip
import game.papiano.midieditor.midi.MidiMessage
import game.papiano.midieditor.midi.MidiPastePlan
import game.papiano.midieditor.midi.MidiProject
import game.papiano.midieditor.midi.MidiTrack

internal data class ArrangementLane(val id:Long,val name:String,val channelNumbers:List<Int>,
    val inlinePedal:Int?=null,val pedalChannel:Int?=inlinePedal,val headerChannel:Int?=null) {
    // Only a channel with no independently owned note row needs a non-MIDI shell.
    val channelOnly:Boolean get()=headerChannel!=null && id<0
    // Both a real piano track and a dedicated automation track own clips.
    // Note drops, however, must remain restricted to note tracks.
    val clipRow:Boolean get()=!channelOnly && inlinePedal==null && channelNumbers.isNotEmpty()
    val noteRow:Boolean get()=clipRow && pedalChannel==null
}

/** Source MTrk order and displayed channel/automation order differ. Build indices once for a
 * visible selection/clipboard rather than scanning every lane for every ghost note and frame. */
internal class ArrangementRowPositions(private val tracks:List<MidiTrack>, lanes:List<ArrangementLane>){
    private val source=buildMap { tracks.forEachIndexed { i,t->putIfAbsent(t.id,i) } }
    private val displayed=buildMap { lanes.forEachIndexed { i,t->putIfAbsent(t.id,i) } }
    fun displayRow(id:Long?)=displayed[id]?:-1
    fun sourceRow(id:Long)=source[id]?:-1
    fun relativeRow(base:Int,offset:Int):Int =
        if(base<0) -1 else tracks.getOrNull(base+offset)?.let{displayRow(it.id)}?:-1
}

/** A track-open command is navigation, not a timeline hit or a request to create a clip. */
internal fun navigationClip(clips:List<MidiClip>,tick:Long):MidiClip? =
    clips.asSequence().filterNot{it.deleted}.minWithOrNull(compareBy<MidiClip>{
        when { tick<it.startTick->it.startTick-tick; tick>=it.endTick->tick-(it.endTick-1); else->0L }
    }.thenBy{it.startTick}.thenBy{it.id})

internal fun arrangementLanes(model:MidiProject):List<ArrangementLane> {
    val explicit=model.clipLayout.asSequence().filterNot{it.deleted}.map{it.trackId}.toSet()
    val rows=model.tracks.mapNotNull{track->
        if(track.isChannelSetup)return@mapNotNull null
        val owner=model.pedalLaneForTrack(track.id)
        if(owner!=null && owner!=track.id)return@mapNotNull null
        val pedal=model.sustainChannelForTrack(track.id)
        val channels=when {
            pedal!=null->listOf(pedal)
            track.arrangementChannels.isNotEmpty()->track.arrangementChannels
            track.id in explicit->track.channelNumbers
            else->emptyList()
        }
        if(channels.isEmpty())null else ArrangementLane(track.id,track.name,channels,pedalChannel=pedal)
    }
    val byChannel=rows.groupBy{it.channelNumbers.first()}
    return buildList {
        for(ch in 0..15){
            addAll(byChannel[ch].orEmpty().sortedBy{it.pedalChannel!=null})
            if(model.sustainTrackForChannel(ch)==null && model.controlIndex.hasController(ch,64)){
                // A view of original events, not a new track or a copy of the pedal.
                add(ArrangementLane(-1L-ch,"Sustain Pedal",listOf(ch),inlinePedal=ch))
            }
        }
    }
}

/** Display hierarchy never changes physical MTrk order or creates source events. For an
 * imported multi-channel MTrk, show its one physical clip row once, under its first
 * channel. All its real channels still have independently addressable parent menus. */
internal fun arrangementChannels(model:MidiProject,tracks:List<ArrangementLane>):List<Int> =
    (tracks.flatMap{it.channelNumbers}+model.tracks.filter{it.isChannelSetup}.flatMap{it.channelNumbers}).distinct().sorted()

internal fun arrangementDisplayRows(model:MidiProject,tracks:List<ArrangementLane>):List<ArrangementLane> {
    val byChannel=tracks.groupBy{it.channelNumbers.firstOrNull()}
    return buildList {
        for(ch in arrangementChannels(model,tracks)){
            val members=byChannel[ch].orEmpty()
            val firstNote=members.firstOrNull{it.noteRow}
            if(firstNote==null)add(ArrangementLane(Long.MIN_VALUE+ch,"CH ${ch+1}",listOf(ch),headerChannel=ch))
            for(lane in members)add(if(lane===firstNote)lane.copy(headerChannel=ch)else lane)
        }
    }
}

/** Hidden metadata rows cannot acquire note onsets through a frame paste. A real
 * cross-track release must retain its original (possibly invisible) physical row. */
internal fun acceptsPasteEndpoints(model:MidiProject,plan:MidiPastePlan,lanes:List<ArrangementLane>):Boolean{
    val noteRows=lanes.filter{it.noteRow}.mapTo(HashSet()){it.id}
    val rawById=model.tracks.associateBy{it.id}
    val releaseChannels=HashMap<Long,Int>()
    return plan.targetTrackId in noteRows && plan.endpoints.all{e->
        e.onTrackId in noteRows && (e.offTrackId in noteRows || run{
            val mask=releaseChannels.getOrPut(e.offTrackId){
                rawById[e.offTrackId]?.events?.fold(0){m,event->
                    val msg=event.message as? MidiMessage.Channel
                    if(msg?.isNoteOff==true)m or (1 shl msg.channel) else m
                }?:0
            }
            mask and (1 shl e.channel)!=0
        })
    }
}
