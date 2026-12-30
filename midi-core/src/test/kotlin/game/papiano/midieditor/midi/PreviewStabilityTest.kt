package game.papiano.midieditor.midi

import org.junit.Assert.*
import org.junit.Test

class PreviewStabilityTest {
    @Test fun timePanRetainsOrdinalsAndCloserZoomOnlyAddsDetail(){
        val notes=List(12288){i->MidiNote(1L,2L*i,2L*i+1,0,60,4L*i,4L*i+1,90)}
        val index=MidiNoteIndex(notes)
        var previous:List<MidiNote> = emptyList()
        for(i in 0..24){
            val half=8500L-i*260L;val start=12111L-half;val end=12111L+half
            val now=index.preview(1,start,end,maxItems=50)
            assertTrue(now.size<=50)
            assertTrue(now.containsAll(previous.filter{it.startTick>=start && it.startTick<end}))
            previous=now
        }
        val left=index.preview(1,10000,14000,maxItems=50)
        val right=index.preview(1,10013,14013,maxItems=50)
        assertEquals(left.filter{it.startTick>=10013},right.filter{it.startTick<14000})
        assertEquals(6,stablePreviewOrdinals(5,8,1).single())
    }
    @Test fun realPedalEdgesSurviveSmallCameraChangesAndCc121Reset(){
        fun event(t:Long,id:Long,cc:Int,v:Int)=TrackEvent(7,MidiEvent(t,id,MidiMessage.Channel(0xb0,cc,v)))
        val events=listOf(event(1003,99,64,113),event(1007,105,64,85),event(1010,102,121,0))
        val index=MidiControlIndex(events)
        for(i in 0..30){
            val left=i.toLong();val end=left+16384
            val points=index.pedalPreviewTrace(0,left,end,32)
            assertEquals(listOf(1003L to 113,1007L to 85,1010L to 0),points.drop(1).dropLast(1))
            assertEquals(events,index.pedalPreviewEvents(0,left,end,32))
            assertEquals(99L,index.sustainHolds(0,left,end,32,true).single().startEvent.event.id)
        }
    }
    @Test fun densePedalRetainsIsolatedExtremaWithinBudgetInSourceOrder(){
        val events=List(4096){i->TrackEvent(1,MidiEvent(i.toLong(),i.toLong(),
            MidiMessage.Channel(0xb0,64,if(i==1003)127 else 0)))}
        val index=MidiControlIndex(events)
        for(offset in 0L..30L){
            val result=index.pedalPreviewEvents(0,offset,offset+2048,32)
            assertTrue(result.size<=32);assertTrue(events[1003] in result)
            assertEquals(result,result.distinct().sortedBy{it.event.tick})
        }
    }
}
