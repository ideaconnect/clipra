package tech.idct.clipra.feature.editor

import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which form of the transport's time fits the room it has (#354). */
class TransportTimeTest {
    private val time = IntSize(64, 15)
    private val total = IntSize(80, 15)
    private val gap = 6

    private fun form(maxWidth: Int, maxHeight: Int = 48) =
        timeForm(time, total, gap, maxWidth, maxHeight)

    @Test
    fun sideBySideWhileBothFitOnOneLine() {
        assertEquals(TimeForm.Inline, form(150))
        assertEquals(TimeForm.Inline, form(400))
    }

    @Test
    fun theDurationGoesUnderTheTimecodeWhenTheLineIsTooShort() {
        assertEquals(TimeForm.Stacked, form(149))
        assertEquals(TimeForm.Stacked, form(80))
        assertEquals(TimeForm.Stacked, form(80, maxHeight = 30))
    }

    @Test
    fun onlyThePlayheadsTimeWhenTwoLinesDoNotFit() {
        // Narrower than the duration.
        assertEquals(TimeForm.TimeOnly, form(79))
        assertEquals(TimeForm.TimeOnly, form(64))
        // Two lines taller than the row, as with the font at 200%.
        assertEquals(TimeForm.TimeOnly, form(149, maxHeight = 29))
    }

    @Test
    fun nothingWhenNotEvenTheTimecodeFits() {
        assertEquals(TimeForm.None, form(63))
        assertEquals(TimeForm.None, form(400, maxHeight = 14))
    }

    @Test
    fun aRowTooShortForTheTimecodeAndTheDurationSideBySideShowsTheTimecode() {
        val tall = IntSize(80, 20)
        assertEquals(TimeForm.TimeOnly, timeForm(time, tall, gap, 400, 19))
    }
}
