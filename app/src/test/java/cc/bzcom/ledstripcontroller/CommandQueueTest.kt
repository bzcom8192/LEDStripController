package cc.bzcom.ledstripcontroller

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandQueueTest {
    private val poll = Command(byteArrayOf(1), isWrite = false)
    private val queue = CommandQueue(poll, capacity = 4)
    private val sent = mutableListOf<Command>()

    // Like Dispatchers.Main.immediate on the main thread: an idle worker runs inside offer().
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @After
    fun stop() = scope.cancel()

    private fun write() = Command(byteArrayOf(2), isWrite = true, CompletableDeferred())

    @Test
    fun idleWorker_getsEveryPoll() {
        scope.launch { queue.run { sent += it } }
        repeat(8) { queue.offerPoll() }
        assertEquals(8, sent.size)
    }

    @Test
    fun busyWorker_hasAtMostOnePollWaiting() {
        val linkBusy = CompletableDeferred<Unit>()
        scope.launch { queue.run { sent += it; linkBusy.await() } }
        repeat(5) { queue.offerPoll() } // one being sent, one waiting
        assertTrue(queue.offer(write()))
        linkBusy.complete(Unit)
        assertEquals(3, sent.size)
        queue.offerPoll()
        assertEquals(4, sent.size)
    }

    @Test
    fun pollRefusedByFullQueue_canBeQueuedLater() {
        repeat(4) { assertTrue(queue.offer(write())) }
        assertFalse(queue.offer(write()))
        queue.offerPoll()
        scope.launch { queue.run { sent += it } }
        assertEquals(4, sent.size)
        queue.offerPoll()
        assertEquals(5, sent.size)
    }

    @Test
    fun clear_reportsDroppedCommandsAndAllowsPollingAgain() {
        val dropped = write()
        queue.offer(dropped)
        queue.offerPoll()
        queue.clear()
        assertTrue(dropped.result!!.isCompleted)
        assertFalse(runBlocking { dropped.result.await() })
        scope.launch { queue.run { sent += it } }
        assertTrue(sent.isEmpty())
        queue.offerPoll()
        assertEquals(listOf(poll), sent)
    }

    @Test
    fun retry_waitsForABusyLink() = runBlocking {
        var attempts = 0
        assertTrue(retryWhileBusy(5000, 1, { true }) { ++attempts == 30 })
        assertEquals(30, attempts)
    }

    @Test
    fun retry_givesUpAfterTheTimeout() = runBlocking {
        var attempts = 0
        assertFalse(retryWhileBusy(20, 5, { true }) { attempts++; false })
        assertEquals(5, attempts)
    }

    @Test
    fun retry_stopsAtOnceWhenTheLinkIsGone() = runBlocking {
        var attempts = 0
        assertFalse(retryWhileBusy(60_000, 1, { attempts < 3 }) { attempts++; false })
        assertEquals(3, attempts)
    }
}
