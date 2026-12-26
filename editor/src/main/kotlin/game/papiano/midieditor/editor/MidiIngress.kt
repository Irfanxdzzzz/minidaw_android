package game.papiano.midieditor.editor

/** One routed input, stamped in System.nanoTime's timebase before crossing the UI queue.
 * For a fragmented message use the first byte (including an explicit status byte); subsequent
 * running-status messages start with their first data byte. System realtime bytes do not interfere.
 */
internal data class CapturedMidi(val status:Int, val d1:Int, val d2:Int, val nanos:Long, val overflow:Boolean=false) {
    val isFlush get() = status == 0
}
internal class MidiInputDecoder(private val emit:(CapturedMidi)->Unit) {
    private var status=0
    private var first=-1
    private var sysex=false
    private var start:Long?=null
    fun reset(){status=0;first=-1;sysex=false;start=null}
    fun feed(bytes:ByteArray,offset:Int,count:Int,nanos:Long) {
        for(i in offset until offset+count) {
            val b=bytes[i].toInt() and 255
            if(b>=0xf8)continue
            if(b==0xf0){reset();sysex=true;continue}
            if(b==0xf7){reset();continue}
            if(sysex)continue
            if(b>=0x80){
                status=if(b<=0xef)b else 0
                first=-1;start=nanos
                continue
            }
            if(status==0)continue
            if(start==null)start=nanos
            val one=(status and 0xf0)==0xc0 || (status and 0xf0)==0xd0
            if(one || first>=0){
                emit(CapturedMidi(status,if(one)b else first,if(one)0 else b,start!!))
                first=-1;start=null
            }else first=b
        }
    }
}
/** One cancellable main-thread wake for all input. A valid future timestamp is not auditioned
 * early. Time ties preserve source order. Flush and session boundaries drop future messages
 * and incomplete packets; already-due input crosses to the editor with its original timing. */
internal class MidiIngress(
    private val post:(Long,Runnable)->Unit,
    private val remove:(Runnable)->Unit,
    private val deliver:(CapturedMidi)->Unit,
    private val now:()->Long=System::nanoTime,
    private val capacity:Int=16_384
) {
    private data class Item(val message:CapturedMidi,val serial:Long)
    private val queue=java.util.PriorityQueue(compareBy<Item>{it.message.nanos}.thenBy{it.serial})
    private var serial=0L
    private var closed=false
    private var scheduled:Long?=null
    private var overflow=false
    private var received=0L
    private val callback=Runnable { drainScheduled() }
    private val decoder=MidiInputDecoder { event ->
        val kind=event.status and 0xf0
        if(kind==0x80 || kind==0x90 || kind==0xb0 && (event.d1==64 || event.d1==120 || event.d1==123))
            enqueue(event)
    }
    private fun enqueue(event:CapturedMidi) {
        if(overflow)return
        if(queue.size>=capacity){
            queue.removeAll{it.message.nanos>received}
            // Keep already-due messages then release hardware-owned voices. Announce loss.
            queue.add(Item(CapturedMidi(0,0,0,received,true),serial++));overflow=true
        }else queue.add(Item(event,serial++))
    }
    @Synchronized fun receive(bytes:ByteArray,offset:Int,count:Int,timestamp:Long) {
        if(closed)return
        received=now()
        decoder.feed(bytes,offset,count,if(timestamp>0L)timestamp else received)
        schedule()
    }
    @Synchronized fun flush() {
        if(closed)return
        decoder.reset();received=now()
        queue.removeAll{it.message.nanos>received}
        enqueue(CapturedMidi(0,0,0,received))
        schedule()
    }
    private fun schedule() {
        val next=queue.peek()?.message?.nanos
        if(next==scheduled)return
        if(scheduled!=null)remove(callback)
        scheduled=next
        if(next!=null){
            // Recheck long delays periodically, bound arithmetic, never deliver ahead of time.
            val delayNs=(next-now()).coerceIn(0L,60_000_000_000L)
            post((delayNs+999_999L)/1_000_000L,callback)
        }
    }
    private fun consume(cutoff:Long,limit:Int):List<CapturedMidi>{
        val batch=ArrayList<CapturedMidi>()
        while(batch.size<limit && queue.isNotEmpty() && queue.peek().message.nanos<=cutoff){
            val next=queue.remove().message
            batch.add(next)
            if(next.overflow){overflow=false;decoder.reset()}
        }
        return batch
    }
    private fun drainScheduled(){
        val batch=synchronized(this){
            if(closed)return
            scheduled=null
            consume(now(),256).also{schedule()}
        }
        batch.forEach(deliver)
    }
    /** Main thread only: detach a batch under lock, then call audio/UI with no receiver lock held. */
    fun boundary():Long{
        val (cutoff,batch)=synchronized(this){
            val t=now()
            if(closed)return t
            val due=consume(t,Int.MAX_VALUE)
            queue.clear();decoder.reset();overflow=false;schedule()
            t to due
        }
        batch.forEach(deliver)
        return cutoff
    }
    @Synchronized fun close(){closed=true;queue.clear();decoder.reset();remove(callback);scheduled=null}
}
