package game.papiano.midieditor.editor
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class ComposePreviewRegressionTest {
 @Test fun composeCoalescedRequestsStillPublishCurrentSample()=runBlocking {
    val state=mutableStateOf("A"); val aStarted=CompletableDeferred<Unit>(); val aRelease=CompletableDeferred<Unit>()
    val bStarted=CompletableDeferred<Unit>(); val bRelease=CompletableDeferred<Unit>()
    val committed=CompletableDeferred<Pair<String,String>?>()
    val emitted=mutableListOf<String>(); val prepared=mutableListOf<String>()
    val worker=launch {
       snapshotFlow{state.value}.conflate().collectLatest { emission ->
          emitted+=emission
          val ready=prepareLatestPreview({state.value},{true}){wanted->
             prepared+=wanted
             if(prepared.size==1){aStarted.complete(Unit);aRelease.await()}
             if(wanted=="B"){bStarted.complete(Unit);bRelease.await()}
             "notes for $wanted"
          }
          committed.complete(ready)
       }
    }
    try{
      withTimeout(5000) {
       aStarted.await()
       state.value="B";aRelease.complete(Unit);bStarted.await()
       state.value="A";Snapshot.sendApplyNotifications();bRelease.complete(Unit)
       assertEquals("A" to "notes for A",committed.await())
       assertEquals(listOf("A"),emitted)
       assertEquals(listOf("A","B","A"),prepared)
      }
    }finally{worker.cancelAndJoin()}
 }
 @Test fun newerFlowEmissionCancelsOldWorkAndCannotPublishStaleIndex()=runBlocking {
    val state=mutableStateOf("old")
    val oldStarted=CompletableDeferred<Unit>();val oldCancelled=CompletableDeferred<Unit>()
    val published=CompletableDeferred<Pair<String,String>?>()
    val worker=launch {
        snapshotFlow{state.value}.conflate().collectLatest{
            val result=prepareLatestPreview({state.value},{true}) { wanted ->
                if(wanted=="old"){
                    oldStarted.complete(Unit)
                    try{awaitCancellation()}finally{oldCancelled.complete(Unit)}
                }
                "notes for $wanted"
            }
            published.complete(result)
        }
    }
    try{
        withTimeout(5000){
            oldStarted.await();state.value="new";Snapshot.sendApplyNotifications()
            oldCancelled.await()
            assertEquals("new" to "notes for new",published.await())
        }
    }finally{worker.cancelAndJoin()}
 }
}
