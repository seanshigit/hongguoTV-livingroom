// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PreparedSlotTest {
    private class Resource: Closeable {
        var closes=0
        override fun close() { closes++ }
    }

    @Test fun failedReadyPreparationIsClosedAndCannotBeClaimedAtEpisodeEnd() {
        val slot=PreparedSlot<Resource>({ 0L })
        val ticket=slot.begin("next:720")
        val failed=Resource()
        assertTrue(slot.complete(ticket,"next:720",failed))
        assertTrue(slot.invalidate(ticket,"next:720"))
        assertEquals(1,failed.closes)
        assertFalse(slot.isFresh("next:720"))
        assertNull(slot.take("next:720"))
    }

    @Test fun failurePostedAfterHandoffCannotCloseTheActiveResource() {
        val slot=PreparedSlot<Resource>({ 0L })
        val ticket=slot.begin("next:720")
        val active=Resource()
        slot.complete(ticket,"next:720",active)
        assertSame(active,slot.take("next:720"))
        assertFalse(slot.invalidate(ticket,"next:720"))
        assertEquals(0,active.closes)
        active.close()
    }

    @Test fun oldFailureCannotInvalidateANewerAttemptForTheSameEpisode() {
        val slot=PreparedSlot<Resource>({ 0L })
        val firstTicket=slot.begin("next:720")
        val first=Resource()
        slot.complete(firstTicket,"next:720",first)
        val secondTicket=slot.begin("next:720")
        val second=Resource()
        slot.complete(secondTicket,"next:720",second)
        assertEquals(1,first.closes)
        assertFalse(slot.invalidate(firstTicket,"next:720"))
        assertFalse(slot.invalidate(secondTicket,"other:720"))
        assertTrue(slot.isFresh("next:720"))
        assertSame(second,slot.take("next:720"))
        assertEquals(0,second.closes)
        second.close()
    }

    @Test fun queuedPublicationCannotUseFreshnessOfANewerPreparationForTheSameEpisode() {
        val slot=PreparedSlot<Resource>({ 0L })
        val oldTicket=slot.begin("next:720")
        val old=Resource()
        assertTrue(slot.complete(oldTicket,"next:720",old))
        // Completion has queued a UI publication, but a retry wins before it runs.
        val currentTicket=slot.begin("next:720")
        val current=Resource()
        assertTrue(slot.complete(currentTicket,"next:720",current))
        assertEquals(1,old.closes)
        assertTrue(slot.isFresh("next:720"))
        assertFalse(slot.isFresh(oldTicket,"next:720"))
        assertTrue(slot.isFresh(currentTicket,"next:720"))
        assertSame(current,slot.take("next:720"))
        assertFalse(slot.isFresh(currentTicket,"next:720"))
        current.close()
    }

    @Test fun completionAfterFailureDiscardsItsResourceWithoutReplacingNewerWork() {
        val slot=PreparedSlot<Resource>({ 0L })
        val oldTicket=slot.begin("next:720")
        val ready=CountDownLatch(1)
        val finish=CountDownLatch(1)
        val old=Resource()
        val worker=Thread {
            ready.countDown()
            finish.await(2,TimeUnit.SECONDS)
            slot.complete(oldTicket,"next:720",old)
        }
        worker.start()
        try {
            assertTrue(ready.await(2,TimeUnit.SECONDS))
            assertTrue(slot.invalidate(oldTicket,"next:720"))
            val current=Resource()
            val currentTicket=slot.begin("next:720")
            slot.complete(currentTicket,"next:720",current)
            finish.countDown(); worker.join(2000)
            assertFalse(worker.isAlive)
            assertEquals(1,old.closes)
            assertSame(current,slot.take("next:720"))
            assertEquals(0,current.closes)
            current.close()
        } finally { finish.countDown(); worker.join(2000) }
    }

    @Test fun customCloserHandlesEvictionStaleCompletionMismatchExpiryAndClear() {
        var now = 0L
        val retired = mutableListOf<Resource>()
        val slot = PreparedSlot<Resource>(clock = { now }, ttl = 100L, closer = { r -> retired += r; r.close() })

        val r1 = Resource()
        val t1 = slot.begin("ep1")
        assertTrue(slot.complete(t1, "ep1", r1))

        // Replacing via begin() routes r1 through custom closer.
        val t2 = slot.begin("ep2")
        assertEquals(listOf(r1), retired)
        assertEquals(1, r1.closes)

        // Stale completion routes straight through custom closer.
        val stale = Resource()
        assertFalse(slot.complete(t1, "ep1", stale))
        assertEquals(listOf(r1, stale), retired)

        // Mismatched take() evicts via custom closer.
        val r2 = Resource()
        assertTrue(slot.complete(t2, "ep2", r2))
        assertNull(slot.take("ep3"))
        assertEquals(listOf(r1, stale, r2), retired)

        // Expired take() evicts via custom closer.
        val r3 = Resource()
        val t3 = slot.begin("ep3")
        assertTrue(slot.complete(t3, "ep3", r3))
        now = 101L
        assertNull(slot.take("ep3"))
        assertEquals(listOf(r1, stale, r2, r3), retired)

        // Successful fresh take() transfers ownership without calling closer.
        val r4 = Resource()
        val t4 = slot.begin("ep4")
        assertTrue(slot.complete(t4, "ep4", r4))
        assertSame(r4, slot.take("ep4"))
        assertEquals(0, r4.closes)
        assertFalse(r4 in retired)

        // clear() routes held item through custom closer.
        val r5 = Resource()
        val t5 = slot.begin("ep5")
        assertTrue(slot.complete(t5, "ep5", r5))
        slot.clear()
        assertEquals(listOf(r1, stale, r2, r3, r5), retired)
    }
}
