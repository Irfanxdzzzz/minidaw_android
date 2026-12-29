package game.papiano.midieditor.midi

enum class NoteTransform { MOVE, LEFT, RIGHT }

/** Immutable lookup reused by all drag/paste checks in one revision. Separate sorted
 * source/time intervals matter when clips move out of their original source order. */
internal class ClipEditRanges(layout:List<MidiClip>) {
    private data class Interval(val a:Long,val b:Long,val clip:MidiClip)
    private class Row(val clips:List<MidiClip>) {
        val source by lazy { clips.map{Interval(maxOf(it.sourceStart,it.sourceAt(it.startTick)),
            minOf(it.sourceEnd,it.sourceAt(it.endTick)),it)}.filter{it.b>it.a}.sortedBy{it.a} }
        val timeline by lazy { clips.map{Interval(it.startTick,it.endTick,it)}.sortedBy{it.a} }
    }
    private val rows=layout.groupBy{it.trackId}.mapValues{(_,r)->Row(r.filterNot{it.deleted})}
    fun clip(trackId:Long,start:Long,end:Long,timeline:Boolean):MidiClip? {
        val row=rows[trackId]?:return null // No authored clip bounds on this row.
        val windows=if(timeline)row.timeline else row.source
        var lo=0;var hi=windows.size
        while(lo<hi){val mid=(lo+hi) ushr 1;if(windows[mid].a<=start)lo=mid+1 else hi=mid}
        val interval=windows.getOrNull(lo-1)
        require(interval!=null && start<interval.b && end<=interval.b){
            "Outside clip range: extend the clip or create another clip"
        }
        return interval.clip
    }
}

internal fun MidiProject.requireEditableNoteRange(trackId:Long,start:Long,end:Long) {
    require(start in 0..0x0fffffffL && end in start..0x0fffffffL){"Note exceeds supported MIDI time range"}
    require(!isDedicatedPedalTrack(trackId)){"Notes cannot be placed on a Sustain Pedal row"}
    editRanges.clip(trackId,start,end,false)
}

/** Project-identity-bound geometric placement. No MIDI objects, event IDs, history, or
 * source edits are allocated by pointer movement. Full pairing is verified at confirmation. */
data class MidiPasteEndpoint(val onTrackId:Long,val offTrackId:Long,val channel:Int)

class MidiPastePlan internal constructor(internal val snapshot:MidiProject,
    val targetTrackId:Long,val targetTick:Long,val targetKey:Int,internal val notes:List<Note>) {
    /** Exact physical rows touched by this plan, including cross-row releases but not
     * empty gaps in the selection frame. Allows a UI to enforce its row-role policy. */
    val destinationTrackIds:Set<Long> by lazy {
        buildSet {
            for(note in notes){ add(note.onTrack); add(note.offTrack) }
        }
    }
    /** A destination's onset and release can live on different physical SMF tracks. */
    val endpoints:List<MidiPasteEndpoint> by lazy { notes.map{MidiPasteEndpoint(it.onTrack,it.offTrack,it.entry.channel)}.distinct() }
    internal data class Note(val onTrack:Long,val offTrack:Long,val pitch:Int,val start:Long,
        val end:Long,val entry:MidiClipboard.Entry,val owner:MidiClip?=null)
}

fun MidiProject.planPaste(clipboard:MidiClipboard,targetTrackId:Long,targetTick:Long,
    targetKey:Int?=null,timeline:Boolean=false,ownerClipId:Long?=null):MidiPastePlan {
    val selected=ownerClipId?.let{id->requireNotNull(clipsForTrack(targetTrackId).firstOrNull{it.id==id}){"Choose the clip again"}}
    require(targetTick in (if(selected!=null && !timeline)-MAX_TICK else 0L)..MAX_TICK){"Invalid paste tick"}
    require(clipboard.durationTicks<=0x0fffffffL-targetTick){"Copied selection exceeds supported MIDI time range"}
    val row=tracks.indexOfFirst{it.id==targetTrackId}
    require(row>=0){"Unknown paste track"}
    require(!tracks[row].isChannelSetup){"Add a note track to this channel first"}
    val key=targetKey?:clipboard.originKey
    require(key in 0..127 && key+clipboard.maxKey-clipboard.originKey<=127){"Copied pitches do not fit at this destination"}
    require(row+clipboard.minTrackOffset>=0 && row+clipboard.maxTrackOffset<tracks.size){"Copied track rows do not fit at this destination"}
    require(tracks.sumOf{it.events.size.toLong()}+2L*ownedNotes.size+2L*clipboard.size<=MidiCodec.MAX_EVENTS){"Copied notes exceed the MIDI event limit"}
    val rows=HashMap<Long,List<MidiClip>>()
    fun ownerAt(id:Long,tick:Long):MidiClip? {
        if(selected!=null && selected.trackId==id)return selected
        if(!timeline)return null
        val clips=rows.getOrPut(id){clipsForTrack(id).sortedBy{it.startTick}}
        // At an exact shared boundary pick the clip opening there. A gap after an
        // existing clip belongs to the previous one; a leading gap to the first.
        var lo=0;var hi=clips.size
        while(lo<hi){val m=(lo+hi) ushr 1;if(clips[m].startTick<=tick)lo=m+1 else hi=m}
        return clips.getOrNull(lo-1)?:clips.firstOrNull()
    }
    val notes=clipboard.entries.map{e->
        val destStart=Math.addExact(targetTick,e.startOffset);val destEnd=Math.addExact(targetTick,e.endOffset)
        require(destEnd<=0x0fffffffL){"Paste exceeds supported MIDI time range"}
        val onRow=tracks[row+e.onTrackOffset];val offRow=tracks[row+e.offTrackOffset]
        require(!onRow.isChannelSetup&&!offRow.isChannelSetup){"Choose note tracks, not channel setup"}
        val onTrack=onRow.id;val offTrack=offRow.id
        require(pedalLaneForTrack(onTrack)==null && pedalLaneForTrack(offTrack)==null){"Notes cannot be pasted on a Sustain Pedal row"}
        var start=destStart;var end=destEnd
        val clip=ownerAt(onTrack,destStart)
        var privateOwner:MidiClip?=null
        if(clip!=null){
            if(timeline){start=Math.subtractExact(start,clip.offset);end=Math.subtractExact(end,clip.offset)}
            val projectStart=Math.addExact(start,clip.offset);val projectEnd=Math.addExact(end,clip.offset)
            require(projectStart in 0..MAX_TICK && projectEnd in projectStart..MAX_TICK){"Paste must fit within supported project time"}
            require(start in -MAX_TICK..MAX_TICK && end in start..MAX_TICK){"Paste exceeds supported clip time"}
            if(projectStart !in clip.startTick until clip.endTick || projectEnd>clip.endTick ||
                start !in clip.sourceStart until clip.sourceEnd || end>clip.sourceEnd)privateOwner=clip
        } else editRanges.clip(onTrack,destStart,destEnd,timeline)
        MidiPastePlan.Note(onTrack,offTrack,key+e.pitchOffset,start,end,e,privateOwner)
    }
    return MidiPastePlan(this,targetTrackId,targetTick,key,notes)
}

/** A detached clip snapshot, retaining leading/trailing silence and trimmed note endpoints.
 * Channel controls are not notes. Never silently drop pedal belonging to a recorded take. */
class MidiClipClipboard private constructor(val originTrackId:Long,val originTick:Long,
    val durationTicks:Long,internal val notes:MidiClipboard,internal val channels:Set<Int>) {
    val originKey:Int get()=notes.originKey
    fun previewNotes(limit:Int):List<MidiClipboard.PreviewNote> {
        val delta=notes.originTick-originTick
        return notes.previewNotes(limit).map{it.copy(startOffset=it.startOffset+delta,endOffset=it.endOffset+delta)}
    }
    companion object {
        fun capture(project:MidiProject,trackId:Long,clipId:Long):MidiClipClipboard {
            val row=project.tracks.firstOrNull{it.id==trackId}?:throw IllegalArgumentException("Unknown clip track")
            require(project.pedalLaneForTrack(trackId)==null){"Sustain automation cannot be copied as a note clip"}
            val c=requireNotNull(project.clipsForTrack(trackId).firstOrNull{it.id==clipId}){"Clip no longer exists"}
            if(project.isRecordedTake(trackId))require(row.events.none{e->
                (e.message as? MidiMessage.Channel)?.let{it.command==0xb0 && it.data1==64}==true
            }){"This take contains owned pedal automation; copying it as a note clip would lose that data"}
            val notes=project.visibleClipNotes(trackId,c.id).map{n->
                n.copy(startTick=n.startTick+c.offset,endTick=n.endTick+c.offset)
            }
            return MidiClipClipboard(trackId,c.startTick,c.endTick-c.startTick,
                MidiClipboard.fromNotes(project,notes).forClipDestination(null),
                notes.mapTo(HashSet()){it.channel}.ifEmpty{row.arrangementChannels.toSet()})
        }
    }
}

internal data class NewClipLayout(val window:MidiClip,val row:List<MidiClip>)
internal fun MidiProject.planNewClip(trackId:Long,startTick:Long,endTick:Long):NewClipLayout {
    val t=tracks.firstOrNull{it.id==trackId}?:throw IllegalArgumentException("Unknown MIDI track")
    require(!t.isChannelSetup){"Add a note track to this channel first"}
    val owner=pedalLaneForTrack(trackId)
    require(owner==null || owner==trackId){"Edit the shared channel pedal lane instead of its imported source row"}
    require(startTick>=0 && endTick>startTick && endTick<=0x0fffffffL){"Enter a positive MIDI clip range within the supported tick limit"}
    val row=clipLayout.filter{it.trackId==trackId}.ifEmpty{clipsForTrack(trackId)}
    val id=if(row.isEmpty())0L else Math.addExact(row.maxOf{it.id},1L)
    val tail=sustainChannelForTrack(trackId)?.let{ch->
        controlIndex.query(ch,64,0,Long.MAX_VALUE).lastOrNull{!isRecordedTake(it.trackId)}?.event?.tick?.let{shiftTick(it,1)}
    }?:0L
    // Cross-track releases can outlive every event physically stored on this row.
    val lastNote=rawNoteIndex.notesForTrack(trackId).maxOfOrNull{it.endTick}?:0L
    val anchor=if(row.isEmpty())startTick else maxOf(startTick,shiftTick(maxOf(t.summary.endTick,lastNote),1),tail,
        row.maxOf{it.sourceAt(it.endTick)},row.maxOf{it.sourceStart})
    require(anchor<=0x0fffffffL-(endTick-startTick)){"Clip source exceeds MIDI time range"}
    val window=MidiClip(id,trackId,if(row.isEmpty())0L else anchor,Long.MAX_VALUE,startTick,endTick,startTick-anchor,pedalOwner=owner!=null)
    val next=(row.map{if(it.sourceEnd>anchor)it.copy(sourceEnd=anchor)else it}+window)
        .map{if(owner!=null)it.copy(pedalOwner=true) else it}
    validateClips(next)
    return NewClipLayout(window,next.sortedBy{it.startTick})
}

/** Preserve original channels on compatible destinations; route an ordinary
 * single-channel clip to the other track's existing single channel. Do not clone
 * the source instrument, volume or CC64 (those belong to the channel, not a note clip). */
internal fun MidiProject.clipPasteChannel(clipboard:MidiClipClipboard,targetTrackId:Long):Int? {
    val dest=tracks.firstOrNull{it.id==targetTrackId}?:throw IllegalArgumentException("Unknown paste track")
    require(pedalLaneForTrack(targetTrackId)==null){"A note clip cannot be pasted on a sustain row"}
    require(!dest.isChannelSetup){"Add a note track to this channel first"}
    val channels=dest.arrangementChannels
    require(channels.isNotEmpty()){"Choose a note track with a MIDI channel"}
    if(targetTrackId==clipboard.originTrackId || channels.containsAll(clipboard.channels))return null
    require(clipboard.channels.size==1 && channels.size==1){"Choose a single-channel destination or one containing all source channels"}
    return channels.single()
}

fun MidiProject.validateClipPaste(clipboard:MidiClipClipboard,targetTrackId:Long,targetTick:Long) {
    clipPasteChannel(clipboard,targetTrackId)
    require(tracks.sumOf{it.events.size.toLong()} + 2L*ownedNotes.size + 2L*clipboard.notes.size<=MidiCodec.MAX_EVENTS){"Copied notes exceed the MIDI event limit"}
    planNewClip(targetTrackId,targetTick,checkedAdd(targetTick,clipboard.durationTicks))
}
