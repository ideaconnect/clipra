package tech.idct.clipra.core.engine.preview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rule that limits the preview's new players after errors (#348): 3 within 10 s. */
class PreviewRetriesTest {

    @Test
    fun theFirstThreeErrorsWithinTheWindowMayRebuildAndTheFourthMayNot() {
        val retries = PreviewRetries()

        val answers = listOf(0L, 1_000L, 2_000L, 3_000L, 9_999L).map { retries.allow(it) }

        assertEquals(listOf(true, true, true, false, false), answers)
    }

    @Test
    fun rebuildsOlderThanTheWindowNoLongerCount() {
        val retries = PreviewRetries()
        listOf(0L, 1_000L, 2_000L).forEach { assertTrue(retries.allow(it)) }

        // The rebuild at 0 leaves the window at 10 s, the one at 1 s at 11 s.
        assertTrue("The rebuild at 0 still counted at 10 s", retries.allow(10_000))
        assertFalse("Three rebuilds were within the window", retries.allow(10_500))
        assertTrue("The rebuild at 1 s still counted at 11 s", retries.allow(11_000))
    }

    @Test
    fun aRefusedErrorDoesNotCount() {
        val retries = PreviewRetries()
        listOf(0L, 1_000L, 2_000L).forEach { assertTrue(retries.allow(it)) }
        assertFalse(retries.allow(9_000))

        // Once the three have left the window, three more may rebuild whatever was refused.
        val answers = listOf(12_000L, 12_001L, 12_002L, 12_003L).map { retries.allow(it) }

        assertEquals(listOf(true, true, true, false), answers)
    }

    @Test
    fun aLongRunOfErrorsRebuildsThreeTimesInEveryWindow() {
        val retries = PreviewRetries()

        // An error every second for a minute.
        val allowed = (0L until 60_000L step 1_000L).filter { retries.allow(it) }

        assertEquals(listOf(0L, 1_000L, 2_000L, 10_000L, 11_000L, 12_000L), allowed.take(6))
        assertEquals(18, allowed.size)
    }
}
