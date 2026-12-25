package game.papiano.midieditor.midi

/** Indexed results must agree with independent straightforward scans, not a render sample. */
object MidiIndexSmoke {
    private fun failure(f:()->Unit) {
        var failed=false
        try{f()}catch(_:IllegalArgumentException){failed=true}
        check(failed){"Expected atomic validation failure"}
    }
    fun viewport() {
        val p=MidiPerformanceBench.fixture(10_000)
        val all=p.notes()
        val index=p.noteIndex
        check(index.size==10_000)
        for(i in 0..70) {
            val from=(i*9371L)%p.durationTicks
            val to=from+if(i%7==0)0 else 3210
            val track=if(i%2==0)null else (i%4).toLong()
            val low=i%70
            val high=low+40
            val expected=all.filter{n->
                (track==null||n.trackId==track)&&n.key in low..high &&
                    (if(from==to) n.startTick<=from&&n.endTick>from
                    else n.startTick<to&&n.endTick>from)
            }
            check(index.query(track,from,to,low,high)==expected)
            check(index.preview(track,from,to,low,high,maxItems=expected.size+1)==expected)
            val sampled=index.preview(track,from,to,low,high,maxItems=12)
            check(sampled.size<=12 && sampled.all{it in expected})
            if(expected.isNotEmpty())check(sampled.isNotEmpty())
        }
        val long=all.first{it.key==111}
        check(index.query(long.trackId,long.startTick+9_000,long.startTick+9_001,111,111).contains(long))
        check(index.byId(long.onEventId)==long)
        check(index.notesForTrack(long.trackId)==all.filter{it.trackId==long.trackId})
        val dense=index.preview(null,0,p.durationTicks+1,maxItems=1024)
        check(dense.size in 1..1024)
        val ed=MidiEditor(MidiProject.blank("Point"))
        val t=ed.project.tracks.first().id
        val point=ed.pasteNotes(listOf(MidiNote(t,100,101,0,42,100,100,80)),t,0).single()
        check(ed.project.noteIndex.query(t,100,100,42,42)==listOf(point))
        check(ed.project.noteIndex.query(t,90,100,42,42).isEmpty())
        check(ed.project.noteIndex.query(t,100,101,42,42)==listOf(point))
    }

    // Independent reference implementation of the previous source-order linear state scan.
    private fun reference(p:MidiProject, tick:Long):List<ChannelState> {
        val state=Array(16){ChannelState(it)}
        val values=Array(16){mutableMapOf<Int,Int>()}
        for(t in p.tracks.flatMap{tr->tr.events.map{TrackEvent(tr.id,it)}}.sortedBy{it.event.tick}) {
            if(t.event.tick>tick)break
            val m=t.event.message as? MidiMessage.Channel?:continue
            val s=state[m.channel]
            state[m.channel]=when(m.command) {
                0xb0 -> if(m.data1==121){
                    values[m.channel].keys.retainAll(setOf(0,7,10,32))
                    s.copy(sustain=0,pitchBend=8192)
                } else {
                    values[m.channel][m.data1]=m.data2
                    when(m.data1){
                        0->s.copy(bankMsb=m.data2)
                        32->s.copy(bankLsb=m.data2)
                        7->s.copy(volume=m.data2)
                        10->s.copy(pan=m.data2)
                        64->s.copy(sustain=m.data2)
                        else->s
                    }
                }
                0xc0->s.copy(program=m.data1)
                0xe0->s.copy(pitchBend=m.data1 or (m.data2 shl 7))
                else->s
            }
        }
        return state.mapIndexed{i,s->s.copy(controls=values[i].toMap())}
    }
    fun controlAndTempo() {
        val ed=MidiEditor(MidiProject.blank("Control"))
        val a=ed.project.tracks[0].id
        val b=ed.addTrack("Other row",0)
        ed.setControl(a,0,20,7,90)
        ed.setControl(a,0,20,64,82)
        ed.setControl(a,0,20,121,0)
        ed.setControl(b,0,20,64,53) // later same tick wins after reset
        ed.setProgram(b,0,25,41,3,2)
        ed.setControl(a,0,30,64,127)
        ed.setControl(b,0,40,121,0)
        ed.setControl(b,0,50,64,21)
        ed.setTempo(a,100,73.0)
        ed.setTempo(a,201,113.0)
        val p=ed.project
        for(tick in 0L..60L)check(p.channelStateAt(tick)==reference(p,tick))
        check(p.channelStateAt(0,20).sustain==53)
        check(p.channelStateAt(0,40).sustain==0)
        check(p.controlIndex.valueAt(0,64,40)==0)
        val raw=p.controlIndex.query(0,64,21,40,true)
        check(raw.map{it.event.tick}==listOf(20L,30L))
        check(raw.first().trackId==b)
        val spans=p.controlIndex.sustainSpans(0,23,60)
        check(spans.map{Triple(it.startTick,it.endTick,it.value)}==listOf(
            Triple(23L,30L,53),Triple(30L,40L,127),Triple(40L,50L,0),Triple(50L,60L,21)))
        val hold=p.controlIndex.sustainHolds(0,35,45).single()
        check(hold.startTick==35L&&hold.endTick==40L&&hold.carryIn&&!hold.openEnd)
        check(hold.actualStartTick==30L&&hold.actualEndTick==40L)
        check((hold.endEvent!!.event.message as MidiMessage.Channel).data1==121)
        check(p.timeSignatureEvents()===p.timeSignatureEvents())
        // Exact arithmetic against BigInteger formula, including inverse and overflow fallback.
        val map=p.tempoEvents()
        fun expected(tick:Long):Long {
            var last=0L;var tempo=500_000L;var numerator=java.math.BigInteger.ZERO
            for(e in map) {
                if(e.tick>tick)break
                numerator+=java.math.BigInteger.valueOf(e.tick-last)*java.math.BigInteger.valueOf(tempo)
                last=e.tick;tempo=e.microsecondsPerQuarter.toLong()
            }
            numerator+=java.math.BigInteger.valueOf(tick-last)*java.math.BigInteger.valueOf(tempo)
            return (numerator/java.math.BigInteger.valueOf(p.ppq.toLong())).min(
                java.math.BigInteger.valueOf(Long.MAX_VALUE)).toLong()
        }
        for(t in listOf(0L,1L,99L,100L,101L,200L,201L,202L,1_000_000L,Long.MAX_VALUE/100_000,Long.MAX_VALUE)) {
            check(p.microsAtTick(t)==expected(t))
            val us=expected(t)
            if(us<Long.MAX_VALUE)check(p.tickAtMicros(us)>=t)
        }
    }
    fun sustainEdits() {
        val ed=MidiEditor(MidiProject.blank("Pedal"))
        val a=ed.project.tracks[0].id
        val b=ed.addTrack("Shared",0)
        ed.setChannelControl(a,0,10,64,33)
        ed.insertSustainSpan(a,0,20,60,100,17)
        ed.setControl(b,0,35,64,83)
        ed.setControl(b,0,90,64,45)
        val held=ed.project.controlIndex.sustainHolds(0,25,50).single()
        check(held.carryIn&&held.openEnd&&held.points.size==2)
        val before=ed.project
        ed.moveSustainHold(held,25,65)
        val after=ed.project
        check(after.controlIndex.query(0,64,0,100).map{it.event.tick to (it.event.message as MidiMessage.Channel).data2}==
            listOf(10L to 33,25L to 100,40L to 83,65L to 17,90L to 45))
        check(ed.undo()&&ed.project==before)
        check(ed.redo()&&ed.project==after)
        val moved=after.controlIndex.sustainHolds(0,0,100).single()
        failure{ed.moveSustainHold(moved,80,120)}
        check(ed.project==after)
        ed.deleteSustainHold(moved)
        // Adjacent partials and a nonredundant release remain; no dummy note or duplicate CC.
        check(ed.project.controlIndex.query(0,64,0,100).map{it.event.tick to (it.event.message as MidiMessage.Channel).data2}==
            listOf(10L to 33,65L to 17,90L to 45))
        check(ed.undo()&&ed.project==after)
        val point=after.controlIndex.query(0,64,40,40).single()
        failure{ed.moveControlPoint(point.trackId,point.event.id,90,82)}
        ed.moveControlPoint(point.trackId,point.event.id,41,84)
        check(ed.project.controlIndex.query(0,64,41,41).single().event.id==point.event.id)
        ed.deleteControlPoint(point.trackId,point.event.id)
        check(ed.project.controlIndex.query(0,64,41,41).isEmpty())
        check(MidiCodec.read(MidiCodec.write(ed.project)).channelStateAt(0,90).sustain==45)
    }
    fun recordingBatch() {
        val ed=MidiEditor(MidiProject.blank("Take"))
        val a=ed.project.tracks[0].id
        val b=ed.addTrack("Shared",0)
        ed.setControl(b,0,21,64,95)
        val before=ed.project
        val notes=listOf(NewMidiNote(a,0,42,3,11,37),NewMidiNote(b,0,45,14,22,89))
        val points=listOf(RecordedControl(a,0,4,64,77),RecordedControl(b,0,21,64,40),
            RecordedControl(a,0,21,64,22),RecordedControl(b,0,23,64,0))
        val inserted=ed.commitRecording(notes,points)
        check(inserted.map{it.startTick to it.endTick}==listOf(3L to 11L,14L to 22L))
        check(ed.project.notes().map{it.velocity}==listOf(37,89))
        check(ed.project.controlIndex.query(0,64,0,30).map{it.event.tick to (it.event.message as MidiMessage.Channel).data2}==
            listOf(4L to 77,21L to 22,23L to 0))
        val after=ed.project
        check(ed.undo()&&ed.project==before)
        check(ed.redo()&&ed.project==after)
        val round=MidiCodec.read(MidiCodec.write(after))
        check(round.notes().map{it.channel to it.velocity}==listOf(0 to 37,0 to 89))
        check(round.controlIndex.valueAt(0,64,21)==22)
        val duplicate=after.tracks[0].events.first()
        failure{after.copy(tracks=after.tracks.map{if(it.id==b)it.copy(events=it.events+duplicate)else it})}
    }
}
