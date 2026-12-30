package game.papiano.midieditor.editor

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LatestPreviewTest {
    @Test fun transientReturnToOriginalRequestCannotStrandEmptyRender()=runBlocking {
        // Simulate the state mutating twice during the asynchronous work while
        // the flow's observed request is still A. No second emission is needed.
        var actual="A"
        val requests=mutableListOf<String>()
        val ready=prepareLatestPreview({actual},{true}){wanted->
            requests+=wanted
            when(requests.size){1->actual="B";2->actual="A"}
            "notes for $wanted"
        }
        assertEquals(listOf("A","B","A"),requests)
        assertEquals("A" to "notes for A",ready)
    }
    @Test fun stableStateDoesNotRepeatWork()=runBlocking {
        var calls=0
        assertEquals(7 to "ready",prepareLatestPreview({7},{true}){calls++;"ready"})
        assertEquals(1,calls)
    }
    @Test fun editedAwayIndexNeverPublishesOldNotes()=runBlocking {
        var current=true
        val ready=prepareLatestPreview({0},{current}){current=false;"old notes"}
        assertNull(ready)
    }
}
