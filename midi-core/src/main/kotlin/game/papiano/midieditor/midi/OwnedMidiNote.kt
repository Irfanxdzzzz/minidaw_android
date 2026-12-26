package game.papiano.midieditor.midi

/** Private source domains are signed: moving a clip right leaves writable space before its
 * original first source tick. Only nonnegative project time is ever written to an SMF. */
internal const val MAX_TICK = 0x0fffffffL
data class ClipNoteSpan(val clipId:Long,val from:Long = -MAX_TICK,val until:Long=MAX_TICK+1) {
    init { require(clipId>=0 && from in -MAX_TICK..MAX_TICK && until in from+1..MAX_TICK+1) }
}
data class OwnedMidiNote(val note:MidiNote,val offCommand:Int,val releaseVelocity:Int,val spans:List<ClipNoteSpan>) {
    init {
        require(offCommand==0x80 || offCommand==0x90 && releaseVelocity==0)
        require(releaseVelocity in 0..127 && spans.isNotEmpty())
        require(note.startTick>=-MAX_TICK && note.endTick<=MAX_TICK)
    }
    internal fun release()=MidiMessage.Channel(offCommand or note.channel,note.key,releaseVelocity)
    /** One note can straddle an authored split; preserve a legato boundary while contiguous. */
    internal fun pieces(clips:Map<Pair<Long,Long>,MidiClip>):List<LongArray> {
        val result=ArrayList<LongArray>()
        for(s in spans){
            val c=clips[note.trackId to s.clipId]?.takeUnless{it.deleted}?:continue
            val a=maxOf(note.startTick,s.from,c.startTick-c.offset)
            val b=minOf(note.endTick,s.until,c.endTick-c.offset)
            if(a>b || a==b && (note.startTick!=note.endTick || a!=note.startTick || a>=s.until || a>=c.endTick-c.offset))continue
            val prev=result.lastOrNull()
            if(prev!=null && prev[2]==a && prev[3]==c.offset){prev[1]=b+c.offset;prev[2]=b}
            else result.add(longArrayOf(a+c.offset,b+c.offset,b,c.offset))
        }
        return result
    }
}
