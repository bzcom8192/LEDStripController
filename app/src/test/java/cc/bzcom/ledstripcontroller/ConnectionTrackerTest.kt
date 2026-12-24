package cc.bzcom.ledstripcontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionTrackerTest {
    private val tracker = ConnectionTracker()

    @Test
    fun secondConnectWhileActive_isRefused() {
        val token = tracker.begin()!!
        assertNull(tracker.begin())
        tracker.advance(token, ConnectionState.SETTING_UP)
        assertNull(tracker.begin())
        tracker.advance(token, ConnectionState.READY)
        assertNull(tracker.begin())
    }

    @Test
    fun canReconnectAfterEndingInAnyState() {
        val stages = listOf(ConnectionState.CONNECTING, ConnectionState.SETTING_UP, ConnectionState.READY)
        for (last in stages) {
            val token = tracker.begin()!!
            stages.filter { it > ConnectionState.CONNECTING && it <= last }
                .forEach { assertTrue(tracker.advance(token, it)) }
            assertEquals(last, tracker.state)
            assertTrue(tracker.finish(token))
            assertEquals(ConnectionState.IDLE, tracker.state)
        }
    }

    @Test
    fun staleCallbacks_cannotTouchNewerConnection() {
        val old = tracker.begin()!!
        tracker.finish(old)
        val new = tracker.begin()!!
        assertNotEquals(old, new)
        assertFalse(tracker.isCurrent(old))
        assertFalse(tracker.advance(old, ConnectionState.READY))
        assertFalse(tracker.finish(old))
        assertEquals(ConnectionState.CONNECTING, tracker.state)
        assertTrue(tracker.isCurrent(new))
    }

    @Test
    fun finish_reportsOnlyOnce() {
        val token = tracker.begin()!!
        assertTrue(tracker.finish(token))
        assertFalse(tracker.finish(token))
        assertFalse(tracker.advance(token, ConnectionState.READY))
    }

    @Test
    fun state_neverMovesBackwards() {
        val token = tracker.begin()!!
        tracker.advance(token, ConnectionState.READY)
        assertFalse(tracker.advance(token, ConnectionState.SETTING_UP))
        assertEquals(ConnectionState.READY, tracker.state)
    }
}
