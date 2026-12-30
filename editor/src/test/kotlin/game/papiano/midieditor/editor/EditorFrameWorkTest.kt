package game.papiano.midieditor.editor

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import game.papiano.midieditor.midi.MidiClip
import game.papiano.midieditor.midi.MidiTrack
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class EditorFrameWorkTest {
    @Test fun playbackFramesDoNotScanTheSelectedClipListAndEditsAreImmediatelyVisible() {
        val clips=List(8192){i->MidiClip(i.toLong(),7,0,1,i.toLong(),i+1L)}
        var reads=0
        fun counted(source:List<MidiClip>):List<MidiClip> = object:AbstractList<MidiClip>() {
            override val size get()=source.size
            override fun get(index:Int):MidiClip { reads++;return source[index] }
        }
        var row by mutableStateOf(counted(clips),referentialEqualityPolicy())
        var id by mutableStateOf<Long?>(8191L)
        val active=activeClipState({id}){row}
        val playhead=mutableLongStateOf(0L)
        repeat(600){frame->
            // Real transport advances snapshot state between draws, not just 600 same-snapshot reads.
            Snapshot.withMutableSnapshot { playhead.longValue=frame.toLong() }
            assertEquals(frame.toLong(),playhead.longValue-active.value!!.offset)
            assertSame(clips.last(),active.value)
        }
        assertEquals("Repeated render/cursor reads reuse one row scan",8192,reads)
        // Same numeric clip ID on another row, updated immutable model, missing ID, no selection.
        val other=clips.last().copy(trackId=42)
        row=counted(listOf(other));assertSame(other,active.value)
        val moved=other.copy(startTick=9000,endTick=9001,offset=809)
        row=counted(listOf(moved));assertSame(moved,active.value)
        id=0;assertNull(active.value)
        id=null;val atNull=reads;repeat(30){assertNull(active.value)}
        assertEquals(atNull,reads)
    }

    @Test fun arrangementGhostFindsTheActualVisibleRowWithoutRescanningLanesPerNote(){
        val tracks=List(256){MidiTrack(it.toLong(),"row $it",emptyList())}
        // A synthetic pedal row has no physical MTrk; row 200 is hidden; channel order differs.
        val visible=listOf(ArrangementLane(-1,"Pedal",listOf(0),inlinePedal=0))+
            tracks.filterNot{it.id==200L}.reversed().map{ArrangementLane(it.id,it.name,listOf(0))}
        var reads=0
        val counted=object:AbstractList<ArrangementLane>(){
            override val size get()=visible.size
            override fun get(index:Int):ArrangementLane { reads++;return visible[index] }
        }
        val positions=ArrangementRowPositions(tracks,counted)
        val source=positions.sourceRow(199)
        val target=visible.indexOfFirst{it.id==201L}
        repeat(512){assertEquals(target,positions.relativeRow(source,2))}
        assertEquals(visible.size,reads)
        assertEquals(-1,positions.relativeRow(source,1))
        assertEquals(-1,positions.relativeRow(-1,1))
        assertEquals(-1,positions.relativeRow(source,999))
        assertEquals(0,positions.displayRow(-1))
        assertEquals(-1,positions.displayRow(null))
    }

    @Test fun pedalCollectorPublishesSettledWindowWhenOneEmissionSeesThreeZoomPositions()=runBlocking {
        val a=PreviewWindow(0L..1024L,0,127)
        val b=PreviewWindow(4096L..5120L,0,127)
        val window=mutableStateOf(a)
        val startA=CompletableDeferred<Unit>();val releaseA=CompletableDeferred<Unit>()
        val startB=CompletableDeferred<Unit>();val releaseB=CompletableDeferred<Unit>()
        val prepared=mutableListOf<PreviewWindow>()
        val ready=CompletableDeferred<List<Int>>()
        val job=launch {
            collectLatestPreview({window.value},{true},{w->
                prepared+=w
                if(prepared.size==1){startA.complete(Unit);releaseA.await()}
                if(w==b){startB.complete(Unit);releaseB.await()}
                // Distinguish return to the held passage from the released distant passage.
                if(w==a)listOf(127,0)else listOf(0)
            }){ready.complete(it)}
        }
        try{
            withTimeout(5000){
                startA.await();window.value=b;releaseA.complete(Unit);startB.await()
                window.value=a;Snapshot.sendApplyNotifications();releaseB.complete(Unit)
                assertEquals(listOf(127,0),ready.await())
                assertEquals(listOf(a,b,a),prepared)
            }
        }finally{job.cancelAndJoin()}
    }
}
