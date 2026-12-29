package tech.idct.clipra.core.engine.render

import android.content.Context
import android.graphics.Bitmap
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.idct.clipra.core.model.Animations
import tech.idct.clipra.core.model.CaptionSpec
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Word

/**
 * Texts and captions in a 4K export (#541): each picture is 33 MB, and a new one is drawn for every
 * frame of a text's animation and for every word a caption highlights. A recycled one has to leave
 * the native heap at once, which it doesn't while the canvas that drew it holds it.
 */
@RunWith(AndroidJUnit4::class)
class ManyTextsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun recycledTextCardsLeaveTheHeap() = assertLetGo("text cards") {
        TextRenderer.render(context, TEXT, card = true, WIDTH, HEIGHT)
    }

    @Test
    fun recycledBlankTextCardsLeaveTheHeap() = assertLetGo("blank text cards") {
        TextRenderer.render(context, TextSpec(""), card = true, WIDTH, HEIGHT)
    }

    @Test
    fun recycledAnimatedTextCardsLeaveTheHeap() = assertLetGo("animated text cards") { i ->
        val motion = Animations.TextMotion("fade_up", (i + 1f) / (PICTURES + 1), exit = false)
        TextRenderer.render(context, TEXT, card = true, WIDTH, HEIGHT, motion)
    }

    @Test
    fun recycledCaptionsLeaveTheHeap() {
        val words = "We finally made it to Lisbon".split(" ").mapIndexed { i, text ->
            Word(text, i * 400_000L, i * 400_000L + 350_000)
        }
        val caption = CaptionSpec(words)
        assertLetGo("captions") { i ->
            CaptionRenderer.render(context, caption, i % words.size, WIDTH, HEIGHT)
        }
    }

    /** Draws [PICTURES] pictures one after the other and recycles each one at once. */
    private fun assertLetGo(what: String, draw: (Int) -> Bitmap) {
        val base = nativeHeap()
        var most = 0L
        repeat(PICTURES) { i ->
            draw(i).recycle()
            most = maxOf(most, Debug.getNativeHeapAllocatedSize() - base)
        }
        Log.i(TAG, "$what: at most ${most / MB} MB more after a recycle()")
        assertTrue("${most / MB} MB more after a recycle()", most < HALF_A_PICTURE)
    }

    /** What the native heap, where bitmaps are, holds once earlier tests' bitmaps are gone. */
    private fun nativeHeap(): Long {
        repeat(2) {
            System.gc()
            System.runFinalization()
        }
        return Debug.getNativeHeapAllocatedSize()
    }

    private companion object {
        const val TAG = "ManyTexts"
        const val MB = 1_000_000L
        const val PICTURES = 30

        /** A 4K frame upright. */
        const val WIDTH = 2160
        const val HEIGHT = 3840
        const val HALF_A_PICTURE = WIDTH * HEIGHT * 4L / 2

        val TEXT = TextSpec("Day two")
    }
}
