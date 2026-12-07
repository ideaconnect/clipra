package tech.idct.clipra.core.engine.render

/**
 * Pauses an export: while closed, the compositor waits before drawing the next frame, so the
 * whole pipeline stops without losing anything; opening it carries on. The preparation before
 * the render waits at it too, through [stopCheck] (#323).
 */
class PauseGate {
    @Volatile
    var closed: Boolean = false
        private set

    private val lock = Object()

    fun close() {
        closed = true
    }

    fun open() = synchronized(lock) {
        closed = false
        lock.notifyAll()
    }

    /** Blocks the calling thread while the gate is closed. */
    fun awaitOpen() = awaitOpen { false }

    /**
     * Blocks the calling thread while the gate is closed, until it opens or [cancelled] is
     * true. [cancelled] is asked at every wake, so a cancel ends the wait within [WAIT_MS] even
     * when nobody opens the gate.
     */
    fun awaitOpen(cancelled: () -> Boolean) {
        if (!closed) return
        synchronized(lock) {
            while (closed && !cancelled()) lock.wait(WAIT_MS)
        }
    }

    /**
     * A stop check for work that polls one between batches (#323): it waits while the gate is
     * closed, so a pause holds the work there, and then answers [cancelled]. A cancel ends the
     * wait within [WAIT_MS], also when nobody opens the gate (a caller that cancels the export's
     * coroutine without opening it).
     */
    fun stopCheck(cancelled: () -> Boolean): () -> Boolean = {
        awaitOpen(cancelled)
        cancelled()
    }

    private companion object {
        const val WAIT_MS = 200L
    }
}
