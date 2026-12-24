package cc.bzcom.ledstripcontroller

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay

/** A frame waiting to be sent. [result], if any, becomes true once the device has acknowledged it. */
class Command(val frame: ByteArray, val isWrite: Boolean, val result: CompletableDeferred<Boolean>? = null)

/** Commands for the device, sent one at a time. Use it from one thread only. */
class CommandQueue(private val poll: Command, capacity: Int = 64) {
    private val channel = Channel<Command>(capacity)
    private var pollWaiting = false

    /** False if the queue is full. */
    fun offer(command: Command): Boolean = channel.trySend(command).isSuccess

    /** Queues the status poll. At most one waits, so a slow link keeps room for commands. */
    fun offerPoll() {
        if (pollWaiting) return
        // Set first: an idle worker takes the poll, and clears this again, inside offer().
        pollWaiting = true
        if (!offer(poll)) pollWaiting = false
    }

    /** Drops everything that is waiting. */
    fun clear() {
        while (true) (channel.tryReceive().getOrNull() ?: break).result?.complete(false)
        pollWaiting = false
    }

    /** The worker: passes the commands to [send] one after another, for ever. */
    suspend fun run(send: suspend (Command) -> Unit) {
        for (command in channel) {
            if (command === poll) pollWaiting = false
            send(command)
        }
    }
}

/**
 * Repeats [attempt] while the Bluetooth stack is busy. False after [timeoutMs], or as soon as
 * [canContinue] says that the link is gone.
 */
internal suspend fun retryWhileBusy(
    timeoutMs: Long, intervalMs: Long, canContinue: () -> Boolean, attempt: () -> Boolean
): Boolean {
    var waited = 0L
    while (canContinue()) {
        if (attempt()) return true
        if (waited >= timeoutMs) return false
        delay(intervalMs)
        waited += intervalMs
    }
    return false
}
