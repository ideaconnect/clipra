package tech.idct.clipra.core.engine.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * The stop check the export's preparation polls (#323): it holds while the gate is closed, goes
 * on once it opens, and ends on a cancel within one wake (200 ms) even when nobody opens it.
 */
class PauseGateTest {
    private val cancelled = AtomicBoolean(false)

    /** Runs [check] on a thread of its own; the future gets its answer and when it came. */
    private fun ask(check: () -> Boolean): CompletableFuture<Pair<Boolean, Long>> {
        val answer = CompletableFuture<Pair<Boolean, Long>>()
        thread(isDaemon = true) { answer.complete(check() to System.nanoTime()) }
        return answer
    }

    private fun CompletableFuture<Pair<Boolean, Long>>.now(): Pair<Boolean, Long>? = getNow(null)

    @Test
    fun anOpenGateDoesNotWait() {
        val check = PauseGate().stopCheck { cancelled.get() }

        assertFalse(ask(check).get(1, TimeUnit.SECONDS).first)
    }

    @Test
    fun aClosedGateHoldsUntilItOpens() {
        val gate = PauseGate().apply { close() }
        val answer = ask(gate.stopCheck { cancelled.get() })

        Thread.sleep(HOLD_MS)
        assertNull("The check went on while the gate was closed", answer.now())

        gate.open()
        val (stopped, _) = answer.get(1, TimeUnit.SECONDS)
        assertFalse("An open is not a stop", stopped)
    }

    @Test
    fun aCancelEndsTheHoldWithinOneWakeWithoutAnOpen() {
        val gate = PauseGate().apply { close() }
        val answer = ask(gate.stopCheck { cancelled.get() })
        Thread.sleep(HOLD_MS)
        assertNull(answer.now())

        val cancelledAt = System.nanoTime()
        cancelled.set(true)
        val (stopped, at) = answer.get(1, TimeUnit.SECONDS)

        assertTrue("A cancel is a stop", stopped)
        assertTrue("The gate stays closed", gate.closed)
        // One wake is 200 ms; the rest is margin for a busy machine.
        val tookMs = (at - cancelledAt) / 1_000_000
        assertTrue("The cancel took $tookMs ms to end the hold", tookMs < 1_000)
    }

    @Test
    fun aCancelWhileOpenIsAStopWithoutAWait() {
        cancelled.set(true)
        val check = PauseGate().stopCheck { cancelled.get() }

        assertEquals(true, ask(check).get(1, TimeUnit.SECONDS).first)
    }

    private companion object {
        /** Long enough for a check that does not wait to have answered. */
        const val HOLD_MS = 400L
    }
}
