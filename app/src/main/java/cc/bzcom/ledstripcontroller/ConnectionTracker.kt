package cc.bzcom.ledstripcontroller

enum class ConnectionState { IDLE, CONNECTING, SETTING_UP, READY }

/**
 * Single source of truth for the connection state. Every attempt gets its own token, so a late
 * callback from an earlier GATT can never change the state of a newer one.
 */
class ConnectionTracker {
    var state = ConnectionState.IDLE
        private set
    private var generation = 0

    /** Starts an attempt, or returns null while another one is still active. */
    fun begin(): Int? {
        if (state != ConnectionState.IDLE) return null
        state = ConnectionState.CONNECTING
        return ++generation
    }

    fun isCurrent(token: Int) = state != ConnectionState.IDLE && token == generation

    fun advance(token: Int, next: ConnectionState): Boolean {
        if (!isCurrent(token) || next <= state) return false
        state = next
        return true
    }

    /** Returns to IDLE. True only for the first call of the current attempt. */
    fun finish(token: Int): Boolean {
        if (!isCurrent(token)) return false
        state = ConnectionState.IDLE
        return true
    }
}
