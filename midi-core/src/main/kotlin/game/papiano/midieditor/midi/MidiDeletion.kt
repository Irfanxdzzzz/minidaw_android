package game.papiano.midieditor.midi

/** Track names, track-local instrument labels, channel/port prefixes and EOT describe a
 * physical MTrk. Unrecognized global data, text/cues, SysEx and conductor bytes are never
 * assumed to belong to a deleted instrument. */
private fun localMeta(m:MidiMessage)=m is MidiMessage.Meta && m.type in listOf(0x03,0x04,0x20,0x21,0x2f)
private fun isPort(e:MidiEvent)=(e.message as? MidiMessage.Meta)?.type==0x21
private fun isGlobal(m:MidiMessage)=m !is MidiMessage.Channel && !localMeta(m)
private fun List<MidiEvent>.portAt(tick:Long,after:Boolean):Int {
    var lo=0;var hi=size
    while(lo<hi){val m=(lo+hi) ushr 1;if(this[m].tick<tick || after && this[m].tick==tick)lo=m+1 else hi=m}
    return getOrNull(lo-1)?.let{(it.message as MidiMessage.Meta).data.singleOrNull()?:-1}?:0
}
internal fun MidiProject.addressedPorts(ch:Int):Set<Int>{
    val ports=HashSet<Int>()
    for(t in tracks){
        var port=0
        for(e in t.orderedEvents){
            val m=e.message
            if(isPort(e))port=(m as MidiMessage.Meta).data.singleOrNull()?:-1
            if(m is MidiMessage.Channel && m.channel==ch ||
                m is MidiMessage.Meta && m.type==0x20 && m.data==listOf(ch))ports.add(port)
        }
    }
    return ports
}
/** FF20 scopes following meta/SysEx until another prefix or any channel voice message.
 * Removing *even an unrelated voice* may otherwise silently rebind a surviving opaque
 * event. Compare original/compacted effective routing by stable raw ID before commit. */
private fun MidiProject.opaqueRoutes():Map<Long,Pair<Int,Int?>> {
    val routes=HashMap<Long,Pair<Int,Int?>>()
    for(t in tracks){
        var prefix:Int?=null;var port=0
        for(e in t.orderedEvents){
            val m=e.message
            when {
                m is MidiMessage.Channel->prefix=null
                m is MidiMessage.Meta && m.type==0x20->prefix=m.data.singleOrNull()?:-1
                isPort(e)->port=(m as MidiMessage.Meta).data.singleOrNull()?:-1
                isGlobal(m) && (m !is MidiMessage.Meta || m.type !in listOf(0x51,0x54,0x58,0x59))->routes[e.id]=port to prefix
            }
        }
    }
    return routes
}
private fun MidiProject.keepRoutes(candidate:MidiProject):MidiProject {
    require(opaqueRoutes()==candidate.opaqueRoutes()){"Channel-prefixed or hardware-port global MIDI would be rerouted. Nothing was deleted."}
    return candidate
}
private fun isHardwareControl(m:MidiMessage.Channel)=!m.isNoteOn && !m.isNoteOff

/** Equivalence oracle, independent of raw event IDs and the new row locations of
 * explicitly migrated setup. A SysEx/global marker cannot silently cross a voice event.
 * Same-key attack/release and same-tick controller order remain exact on every channel. */
private class DeleteSignature(p:MidiProject,ignore:Int?) {
    data class Voice(val tick:Long,val msg:MidiMessage.Channel,val globalIndex:Int,val noteRow:Long?)
    val global=ArrayList<Pair<Long,MidiMessage>>()
    val voice=Array(16){ArrayList<Voice>()}
    init{
        for((row,e) in p.playbackView().timeline()){
            val m=e.message
            if(m is MidiMessage.Channel){
                if(m.channel!=ignore)voice[m.channel].add(Voice(e.tick,m,global.size,
                    row.takeIf{m.isNoteOn || m.isNoteOff}))
            } else if(isGlobal(m))global.add(e.tick to m)
        }
    }
    fun same(other:DeleteSignature)=global==other.global && voice.indices.all{voice[it]==other.voice[it]}
}
private fun neutralRow(id:Long,carry:List<MidiEvent>,fresh:()->Long):MidiTrack {
    val name=MidiEvent(0,fresh(),MidiMessage.Meta(0x03,midiText("Conductor")))
    return MidiTrack(id,"Conductor",listOf(name)+carry)
}
internal fun MidiProject.withoutTrack(id:Long,newTrack:()->Long,fresh:()->Long):MidiProject {
    val removed=tracks.firstOrNull{it.id==id}?:error("Track no longer exists")
    // Tracks carry sound on behalf of their MIDI channel, not the other way around.
    // When removing its final child, keep a routing-only row. Let the normal
    // checked migration below preserve bank/program, CCs, timing and ordering.
    // A separate Delete Channel action removes this shell, even if it has no clips.
    val shellChannels=removed.arrangementChannels.filter { ch ->
        !removed.isChannelSetup && sustainChannelForTrack(id)==null &&
        tracks.none{it.id!=id && (it.isChannelSetup || it.arrangementChannels.isNotEmpty() ||
            sustainChannelForTrack(it.id)!=null) && ch in it.channelNumbers}
    }
    if(shellChannels.isNotEmpty()){
        require(tracks.size+shellChannels.size<=MidiCodec.MAX_TRACKS){"No room to retain channel setup; no track was deleted"}
        val shells=shellChannels.map {ch ->
            val name="Channel ${ch+1}"
            MidiTrack(newTrack(),name,listOf(
                MidiEvent(0,fresh(),MidiMessage.Meta(0x03,midiText(name))),
                MidiEvent(0,fresh(),MidiMessage.Meta(0x20,listOf(ch))),
                MidiEvent(0,fresh(),MidiMessage.Meta(0x04,CHANNEL_SETUP_MARKER))))
        }
        val at=tracks.indexOf(removed)
        return copy(tracks=tracks.toMutableList().also{it.addAll(at+1,shells)}).withoutTrack(id,newTrack,fresh)
    }
    val remaining=tracks.filterNot{it.id==id}
    require(remaining.isNotEmpty() || removed.channelNumbers.isNotEmpty() || ownedNotes.isNotEmpty() || clipLayout.any{!it.deleted}){
        "The empty conductor keeps the project timing. There is no musical track to delete."
    }
    require(notes().none{(it.trackId==id)!=(it.offTrackId==id)}) {
        "This track shares note-on/off pairs with another track. Delete those note pairs first."
    }
    val privateChannels=ownedNotes.groupBy{it.note.trackId}.mapValues{(_,notes)->notes.mapTo(HashSet()){it.note.channel}}
    fun MidiTrack.uses(ch:Int)=ch in channelNumbers || ch in privateChannels[this.id].orEmpty()
    val others=remaining.flatMapTo(HashSet()){it.channelNumbers}
    for(o in ownedNotes)if(o.note.trackId!=id)others.add(o.note.channel)
    val pedal=sustainChannelForTrack(id)
    // A recorded take's pedal must go with that performance. The canonical pedal row's
    // visible contents include backing points on imported rows, but never take-owned CC64.
    val take=isRecordedTake(id)
    val stripBacking=pedal!=null && !take
    fun isDeletedPedal(t:MidiTrack,m:MidiMessage.Channel)=stripBacking && m.channel==pedal &&
        m.command==0xb0 && m.data1==64 && !isRecordedTake(t.id)
    val surviving=remaining.map{t->
        if(!stripBacking)t else {
            val trimmed=t.events.filterNot{e->(e.message as? MidiMessage.Channel)?.let{isDeletedPedal(t,it)}==true}
            if(trimmed.size==t.events.size)t else t.copy(events=trimmed)
        }
    }
    val carry=removed.orderedEvents.filter{e->
        val m=e.message
        when(m){
            is MidiMessage.Channel->m.channel in others && isHardwareControl(m) &&
                !(m.command==0xb0 && m.data1==64 && (take || isDeletedPedal(removed,m)))
            else->isGlobal(m)
        }
    }
    val keptNotes=ownedNotes.filterNot{it.note.trackId==id}
    val layout=clipLayout.filterNot{it.trackId==id}
    val refRow=removed.copy(events=carry)
    val originalById=surviving.associateBy{it.id}
    val reference=copy(tracks=tracks.map{t->if(t.id==id)refRow else originalById.getValue(t.id)},clipLayout=layout,ownedNotes=keptNotes)
    if(surviving.isEmpty()){
        val retained=removed.orderedEvents.filter{isGlobal(it.message) || isPort(it)}
        return keepRoutes(copy(tracks=listOf(neutralRow(id,retained,fresh)),clipLayout=emptyList(),ownedNotes=emptyList()))
    }
    if(carry.isEmpty())return keepRoutes(reference.copy(tracks=surviving))
    // MIDI Port changes can route equal channel numbers to physically different
    // devices. Do not migrate opaque/port-addressed data to another physical track.
    val originalPorts=if(removed.metaEvents.none(::isPort))emptyMap() else buildMap{
        var port=0
        for(e in removed.orderedEvents){if(isPort(e))port=(e.message as MidiMessage.Meta).data.singleOrNull()?:-1
            put(e.id,port)}
    }
    val order=tracks.mapIndexed{i,t->t.id to i}.toMap().toMutableMap()
    val old=order.getValue(id)
    // A take owns its performed pedal. Moving backing CC64 into it would cause
    // that independent automation to follow the take after a move/trim. Create
    // a real backing lane only for channels otherwise left entirely with takes.
    val pedalChannels=carry.mapNotNull{e->(e.message as? MidiMessage.Channel)?.takeIf{it.command==0xb0 && it.data1==64}?.channel}.distinct()
    val carriers=pedalChannels.filter{ch->remaining.none{it.uses(ch) && !isRecordedTake(it.id)}}.map{ch->
        val nid=newTrack();order[nid]=old
        MidiTrack(nid,"Sustain Pedal",listOf(MidiEvent(0,fresh(),MidiMessage.Meta(0x03,midiText("Sustain Pedal"))),
            MidiEvent(0,fresh(),MidiMessage.Meta(0x20,listOf(ch))),MidiEvent(0,fresh(),MidiMessage.Meta(0x04,PEDAL_INSTRUMENT))))
    }
    require(surviving.size+carriers.size<=MidiCodec.MAX_TRACKS){"No room for a separate backing-pedal track"}
    val destinations=(surviving+carriers).sortedBy{order.getValue(it.id)}
    val byId=destinations.associateBy{it.id}
    val marked=clipLayout.filter{it.pedalOwner}.mapTo(HashSet()){it.trackId}
    val destPorts=destinations.associate{t->t.id to t.metaEvents.filter(::isPort)}


    val migration=HashMap<Long,MutableList<MidiEvent>>()
    val sinkByKind=HashMap<Pair<Int,Boolean>,MidiTrack>()
    fun nearest(candidates:List<MidiTrack>)=candidates.minByOrNull{kotlin.math.abs(order.getValue(it.id)-old)}
    for(e in carry){
        val m=e.message
        val receiver=if(m is MidiMessage.Channel){
            val isPedal=m.command==0xb0 && m.data1==64
            sinkByKind.getOrPut(m.channel to isPedal){
                val candidates=destinations.filter{t->t.uses(m.channel) && (!isPedal || !isRecordedTake(t.id)) &&
                    // Nonpedal setup must not declassify an unmarked CC-only import.
                    (isPedal || t.sustainRowChannel==null || t.id in marked ||
                        t.metaEvents.any{x->(x.message as MidiMessage.Meta).let{it.type==0x04&&it.data==PEDAL_INSTRUMENT}})}
                requireNotNull(nearest(candidates)){"No safe destination for shared channel ${m.channel+1} setup. No track was deleted."}
            }
        }else nearest(remaining)!!
        val originalPort=originalPorts[e.id]?:0
        require(originalPort>=0 && originalPort==destPorts.getValue(receiver.id).portAt(e.tick,order.getValue(receiver.id)<old)){
            "Shared MIDI setup cannot move to a different hardware port. No track was deleted."
        }
        migration.getOrPut(receiver.id){ArrayList()}.add(e)
    }
    val compact=destinations.map{t->
        val added=migration[t.id]?:return@map t
        val all=if(order.getValue(t.id)<old)t.orderedEvents+added else added+t.orderedEvents
        t.copy(events=all.sortedBy{it.tick})
    }
    val frozen=ArrayList<MidiClip>()
    for((dest,_) in migration)if(layout.none{it.trackId==dest} && byId.getValue(dest).localNotes.notes.isNotEmpty()){
        val natural=clipsForTrack(dest)
        if(natural.isNotEmpty() && compact.firstById(dest).summary.endTick!=byId.getValue(dest).summary.endTick)frozen.addAll(natural)
    }
    val candidate=reference.copy(tracks=compact,clipLayout=layout+frozen)
    require(DeleteSignature(reference,null).same(DeleteSignature(candidate,null))){
        "Shared MIDI controls or global events cannot keep their order on another track. No track was deleted."
    }
    return keepRoutes(candidate)
}
private fun List<MidiTrack>.firstById(id:Long)=first{it.id==id}

internal fun MidiProject.withoutChannel(channel:Int,fresh:()->Long):MidiProject {
    require(channel in 0..15)
    require(tracks.any{channel in it.channelNumbers} || ownedNotes.any{it.note.channel==channel}){"Channel ${channel+1} is not in this project"}
    val ports=addressedPorts(channel)
    require(ports.size<=1 && -1 !in ports){"Channel ${channel+1} is routed to multiple or unknown MIDI ports. No channel was deleted."}
    val kept=ArrayList<MidiTrack>()
    val discarded=HashSet<Long>()
    val stripped=HashSet<Long>()
    val privateNotes=ownedNotes.filterNot{it.note.channel==channel}
    val privateRows=privateNotes.flatMapTo(HashSet()){listOf(it.note.trackId,it.note.offTrackId)}
    for(t in tracks){
        val has=channel in t.channelNumbers || t.events.any{e->(e.message as? MidiMessage.Meta)?.let{it.type==0x20&&it.data==listOf(channel)}==true}
        if(!has){kept.add(t);continue}
        val filtered=t.events.filterNot{e->val m=e.message
            m is MidiMessage.Channel && m.channel==channel || m is MidiMessage.Meta && m.type==0x20&&m.data==listOf(channel)}
        if(t.channelNumbers.any{it!=channel} || t.id in privateRows){
            kept.add(t.copy(events=filtered));continue
        }
        stripped.add(t.id)
        val globals=filtered.filter{isGlobal(it.message)}
        if(globals.isEmpty())discarded.add(t.id) else {
            // Keep this globally meaningful physical MTrk in place. Its former
            // instrument/prefix, channel-only clip bounds and silent tail are gone.
            kept.add(neutralRow(t.id,filtered.filter{isGlobal(it.message) || isPort(it)},fresh))
        }
    }
    // A legal SMF always has at least one track. Do not mint a new channel/program
    // or resurrect an old pedal lane just because the user deleted the last channel.
    if(kept.isEmpty())kept.add(neutralRow(tracks.first().id,emptyList(),fresh))
    val candidate=copy(tracks=kept,clipLayout=clipLayout.filterNot{it.trackId in stripped || it.trackId in discarded},
        ownedNotes=privateNotes)
    require(DeleteSignature(this,channel).same(DeleteSignature(candidate,channel))){
        "Removing this channel would change another channel or global MIDI data. Nothing was deleted."
    }
    return keepRoutes(candidate)
}


/** Empty authored automation can be removed too; live takes cannot be deleted through this command. */
fun MidiProject.hasBackingSustain(channel:Int):Boolean {
    require(channel in 0..15)
    return sustainTrackForChannel(channel)!=null || tracks.any{!isRecordedTake(it.id) && it.summary.pedalMask and (1 shl channel)!=0}
}

/** Sustains in an imported mixed MTrk are a view, never a track to delete. */
fun MidiEditor.deleteBackingSustain(channel:Int) {
    require(channel in 0..15)
    val p=project
    require(p.addressedPorts(channel).let{it.size<=1 && -1 !in it}){"Multiple MIDI ports share this channel; no pedal was deleted."}
    val dedicated=p.sustainTrackForChannel(channel)
    if(dedicated!=null){
        require(!p.isRecordedTake(dedicated)){"Recorded pedal stays attached to its take."}
        val owner=p.tracks.first{it.id==dedicated}
        require(owner.events.none { e -> (e.message as? MidiMessage.Channel)?.let{it.isNoteOn || it.isNoteOff}==true } &&
                p.ownedNotes.none{it.note.trackId==dedicated}){"This pedal track also contains notes; no data was deleted."}
        // Existing track deletion also preserves global data and shared channel setup.
        deleteTrack(dedicated)
        return
    }
    transact{current->
        require(current===p){"Project changed; reopen Sustain"}
        var found=false
        val rows=p.tracks.map{row->
            if(p.isRecordedTake(row.id))row else {
                val events=row.events.filterNot{e->(e.message as? MidiMessage.Channel)?.let{
                    it.channel==channel && it.command==0xb0 && it.data1==64
                }==true}
                if(events.size==row.events.size)row else {found=true;row.copy(events=events)}
            }
        }
        require(found){"No backing sustain to delete. Recorded pedal stays attached to its take."}
        p.keepRoutes(p.copy(tracks=rows))
    }
}
