package game.papiano.midieditor

import org.junit.Assert.*
import org.junit.Test

class AutosaveQueueTest {
    private data class Snapshot(val version: Int)

    @Test fun burstsCoalesceAndNeverOverlapWriters() {
        val queue = AutosaveQueue<Snapshot>()
        val first = Snapshot(1)
        val latest = Snapshot(1000)
        queue.offer(first)
        repeat(998) { queue.offer(Snapshot(it + 2)) }
        queue.offer(latest)
        assertSame(latest, queue.take())
        val next = Snapshot(1001)
        val newest = Snapshot(1002)
        queue.offer(next)
        queue.offer(newest)
        assertThrows(IllegalStateException::class.java) { queue.take() }
        queue.finish(latest)
        assertSame(newest, queue.take())
        queue.finish(newest)
        assertFalse(queue.hasPending)
        assertNull(queue.take())
    }

    @Test fun urgentFlushCarriesToNewerEditAndDoesNotDuplicateActiveWrite() {
        val queue = AutosaveQueue<Snapshot>()
        val first = Snapshot(1)
        val newer = Snapshot(2)
        queue.offer(first, immediate = true)
        queue.offer(newer)
        assertTrue(queue.isUrgent)
        assertSame(newer, queue.take())
        queue.offer(newer, immediate = true)
        assertFalse(queue.hasPending)
        queue.finish(newer)
        assertFalse(queue.isUrgent)
    }

    @Test fun identicalContentNotUsedAsSnapshotIdentity() {
        val queue = AutosaveQueue<Snapshot>()
        val a = Snapshot(7)
        val b = Snapshot(7)
        assertEquals(a, b)
        assertNotSame(a, b)
        queue.offer(a)
        assertSame(a, queue.take())
        queue.offer(b)
        assertTrue(queue.hasPending)
        queue.finish(a)
        assertSame(b, queue.take())
        queue.finish(b)
    }
}
