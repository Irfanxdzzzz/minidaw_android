package game.papiano.midieditor.midi

internal data class GmInsert(val row:Long,val before:Long?,val event:MidiEvent)
internal data class GmPlan(val remove:Set<Long>,val events:List<GmInsert>)

/** Only replace the setup that applies before the first sounding attack at tick zero.
 * Bank Select is pending state latched by a subsequent Program Change, not an
 * immediate timbre switch. Preserve later PCs (even at tick zero after an attack).
 * Restore the former pending bank immediately after the new PC (it does not change
 * the sounding patch). Later PCs and vendor resets retain their original order/meaning. */
internal fun MidiProject.planInitialGmInstrument(trackId:Long,ch:Int,program:Int):GmPlan?{
    val ports=addressedPorts(ch)
    require(ports.size<=1 && -1 !in ports){"Choose an instrument in a single MIDI port project"}
    val timeline=timeline()
    val atZero=timeline.takeWhile{it.event.tick==0L}
    val firstAttack=atZero.indexOfFirst{e->(e.event.message as? MidiMessage.Channel)?.let{it.channel==ch && it.isNoteOn}==true}
    val setup=if(firstAttack<0)atZero else atZero.subList(0,firstAttack)
    val lastPC=setup.indexOfLast{(it.event.message as? MidiMessage.Channel)?.let{m->m.channel==ch && m.command==0xc0}==true}
    val barrier=setup.indexOfLast{it.event.message is MidiMessage.SysEx}
    val replacePc=lastPC>barrier
    val remove=HashSet<Long>()
    var msb:Int?=null;var lsb:Int?=null
    if(replacePc){
        val target=setup[lastPC]
        for(i in barrier+1 until lastPC){
            val m=setup[i].event.message as? MidiMessage.Channel?:continue
            if(m.channel!=ch || m.command!=0xb0)continue
            if(m.data1==0)msb=m.data2 else if(m.data1==32)lsb=m.data2
        }
        if(msb==0 && lsb==0 && (target.event.message as MidiMessage.Channel).data1==program)return null
        remove.add(target.event.id)
        // Reuse only the immediately adjacent bank bytes this PC consumes. Do not
        // erase a previous PC, same-tick pending bank, or cross a SysEx/reset barrier.
        for(i in lastPC-1 downTo 0){
            val e=setup[i];val m=e.event.message as? MidiMessage.Channel?:break
            if(e.trackId!=target.trackId || m.channel!=ch || m.command!=0xb0 || m.data1 !in listOf(0,32))break
            remove.add(e.event.id)
        }
    }
    val row:Long; val before:Long?
    if(replacePc){row=setup[lastPC].trackId;before=setup[lastPC].event.id}
    else if(firstAttack>=0){row=atZero[firstAttack].trackId;before=atZero[firstAttack].event.id}
    else{
        val explicitBarrier=setup.lastOrNull{it.event.message is MidiMessage.SysEx}
        val order=tracks.mapIndexed{i,t->t.id to i}.toMap()
        row=explicitBarrier?.trackId?.takeIf{order.getValue(it)>order.getValue(trackId)}?:trackId
        before=null
    }
    if(ports.isNotEmpty()){
        val target=tracks.first{it.id==row};var port=0
        for(e in target.orderedEvents){if(e.tick>0 || e.id==before)break
            if((e.message as? MidiMessage.Meta)?.type==0x21)port=(e.message as MidiMessage.Meta).data.singleOrNull()?:-1}
        require(port==ports.single()){"Cannot select this instrument on a different MIDI port"}
    }
    val new=ArrayList<GmInsert>()
    fun add(id:Long,anchor:Long?,tick:Long,cmd:Int,d1:Int,d2:Int=0){
        new.add(GmInsert(id,anchor,MidiEvent(tick,0,MidiMessage.Channel(cmd or ch,d1,d2))))
    }
    add(row,before,0,0xb0,0,0);add(row,before,0,0xb0,32,0);add(row,before,0,0xc0,program)
    val order=tracks.mapIndexed{i,t->t.id to i}.toMap()
    val anchor=if(before!=null)timeline.indexOfFirst{it.event.id==before} else timeline.indexOfFirst{
        it.event.tick>0 || order.getValue(it.trackId)>order.getValue(row)
    }.let{if(it<0)timeline.size else it}
    var pendingM:Int?=0;var pendingL:Int?=0
    for(i in 0 until anchor){
        when(val m=timeline[i].event.message){
            is MidiMessage.Channel->if(m.channel==ch && m.command==0xb0){
                if(m.data1==0)pendingM=m.data2
                if(m.data1==32)pendingL=m.data2
            }
            is MidiMessage.SysEx->{
                // Only universal GM1/GM2 system-on is known to reset bank state.
                // An undocumented vendor command must never justify fabricating a bank.
                val d=m.data
                val gm=m.status==0xf0 && d.size==5 && d[0]==0x7e && d[1]==0x7f &&
                    d[2]==0x09 && (d[3]==0x01||d[3]==0x03) && d[4]==0xf7
                pendingM=if(gm)0 else null;pendingL=if(gm)0 else null
            }
            else->Unit
        }
    }
    val futurePC=timeline.asSequence().drop(anchor).any{e->
        e.event.id !in remove && (e.event.message as? MidiMessage.Channel)?.let{it.channel==ch && it.command==0xc0}==true}
    if(futurePC){
        require(pendingM!=null && pendingL!=null){"A vendor MIDI command controls the bank for a later program change. Nothing was changed."}
        if(pendingM!=0)add(row,before,0,0xb0,0,pendingM)
        if(pendingL!=0)add(row,before,0,0xb0,32,pendingL)
    }
    return GmPlan(remove,new)
}
internal fun MidiProject.applyGmPlan(plan:GmPlan,edits:List<GmInsert>):MidiProject {
    val byRow=edits.groupBy{it.row}
    return copy(tracks=tracks.map{t->
        val add=byRow[t.id].orEmpty().groupBy{it.before}
        if(add.isEmpty() && t.events.none{it.id in plan.remove})t else {
            val changed=ArrayList<MidiEvent>()
            for(e in t.orderedEvents){
                add[e.id]?.forEach{changed.add(it.event)}
                if(e.id !in plan.remove)changed.add(e)
            }
            add[null]?.forEach{changed.add(it.event)}
            t.copy(events=changed.sortedBy{it.tick})
        }
    })
}
