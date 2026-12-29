package game.papiano.midieditor.midi

/**
 * A temporary preview of the audible arrangement. Mute follows the track owning a
 * note's attack, including releases written in another SMF track. Shared channel
 * controller/tempo/program data must stay intact; this is not a source edit.
 */
fun MidiProject.auditionView(mutedTrackIds:Set<Long>):MidiProject {
    val audible=playbackView()
    if(mutedTrackIds.isEmpty())return audible
    val removed=HashSet<Long>()
    for(id in mutedTrackIds){
        for(note in audible.noteIndex.notesForTrack(id)){
            removed.add(note.onEventId);removed.add(note.offEventId)
        }
    }
    for(event in audible.unmatchedNoteEvents()){
        val m=event.event.message as? MidiMessage.Channel
        if(event.trackId in mutedTrackIds && m?.isNoteOn==true)removed.add(event.event.id)
    }
    if(removed.isEmpty())return audible
    val tracks=audible.tracks.map{track->
        val kept=track.events.filterNot{it.id in removed}
        if(kept.size==track.events.size)track else track.copy(events=kept)
    }
    // Keep the unmuted transport duration/rewind contract, even when the last
    // note is muted. A deleted event ID is free in this temporary projection.
    val end=audible.durationTicks
    val keptEnd=tracks.maxOf{t->t.events.maxOfOrNull{it.tick}?:0L}
    val padded=if(keptEnd<end)tracks.mapIndexed{i,t->
        if(i==0)t.copy(events=t.events+MidiEvent(end,removed.first(),MidiMessage.Meta(0x2f,emptyList())))else t
    }else tracks
    return audible.copy(tracks=padded)
}
