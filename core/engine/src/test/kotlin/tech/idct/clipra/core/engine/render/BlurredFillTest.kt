package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.engine.media.CutoutMasks
import tech.idct.clipra.core.model.BlendMode
import tech.idct.clipra.core.model.CellRect
import tech.idct.clipra.core.model.ChromaKey
import tech.idct.clipra.core.model.Cutout
import tech.idct.clipra.core.model.Easing
import java.io.File

/**
 * Which pictures fill the Blur background (#334): clipra-desktop's frame plan tests
 * (`frame_builder.rs`), ported, and the cases only mobile has (text cards are pictures, live
 * edits). A photo is a bitmap, so this runs on Robolectric.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class BlurredFillTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)

    private fun photo(id: String, startUs: Long = 0, durationUs: Long = 1_000_000) =
        RenderClip(id, startUs, durationUs, RenderSource.Image(bitmap), fills = true)

    private fun video(id: String) =
        RenderClip(id, 0, 1_000_000, RenderSource.Video("/media/$id.mp4"), fills = true)

    /** A text card: a picture as well, which doesn't fill. */
    private fun card(id: String) = RenderClip(id, 0, 1_000_000, RenderSource.Image(bitmap))

    private fun caption(id: String, startUs: Long = 0) =
        RenderClip(id, startUs, 1_000_000, RenderSource.Drawn { bitmap })

    private fun timeline(vararg layers: RenderLayer, blurred: Boolean = true) = RenderTimeline(
        width = 540,
        height = 960,
        frameRate = 30,
        durationUs = 2_000_000,
        background = 0xFF000000.toInt(),
        layers = layers.toList(),
        blurredFill = blurred,
    )

    private fun fills(timeline: RenderTimeline, timeUs: Long = 500_000, live: LiveEdits? = null) =
        BlurredFill.at(timeline, timeUs, live)

    private fun ids(timeline: RenderTimeline, timeUs: Long = 500_000, live: LiveEdits? = null) =
        fills(timeline, timeUs, live).map { it.clip.id to it.share }

    /** The only fill of [clip] alone on the Blur background: whether it is over its clip. */
    private fun overClip(clip: RenderClip, live: LiveEdits? = null): Boolean =
        fills(timeline(RenderLayer(listOf(clip))), live = live).single().overClip

    @Test
    fun theBlurBackgroundFillsWithTheLowestVideoOrPhoto() {
        val sound = RenderClip("sound", 0, 1_000_000, RenderSource.Audio("/media/a.m4a"))
        val layers = listOf(
            RenderLayer(listOf(caption("caption"), sound)),
            RenderLayer(listOf(video("lowest"))),
            RenderLayer(listOf(photo("above"))),
        )
        val blurred = timeline(*layers.toTypedArray())
        assertEquals(listOf("lowest" to 1f), ids(blurred))
        assertTrue(fills(blurred).single().overClip)
        // Hidden layers don't fill it.
        val hidden = layers.toMutableList().apply { this[1] = this[1].copy(hidden = true) }
        assertEquals(listOf("above" to 1f), ids(timeline(*hidden.toTypedArray())))
        // Other backgrounds have no fills.
        assertEquals(emptyList<Fill>(), fills(timeline(*layers.toTypedArray(), blurred = false)))
        // Nothing to fill with: the background's colour alone.
        assertEquals(emptyList<Fill>(), fills(timeline()))
    }

    @Test
    fun aFillIsUnderItsClipOnlyWhereTheClipIsOpaque() {
        assertTrue(overClip(photo("plain")))
        assertFalse(overClip(photo("faded").copy(opacity = 0.5f)))
        assertFalse(overClip(photo("multiplied").copy(blend = BlendMode.Multiply)))
        // The fill fades with its clip: the share is the whole, and the compositor draws it at
        // the clip's own opacity.
        val half = photo("half").copy(opacity = 0.5f)
        assertEquals(listOf("half" to 1f), ids(timeline(RenderLayer(listOf(half)))))
    }

    @Test
    fun aChromaKeyCountsAsCutOut() {
        val keyed = photo("keyed").copy(cutout = RenderCutout(Cutout(key = ChromaKey()), null))
        assertFalse(overClip(keyed))
    }

    @Test
    fun aPersonCutoutCountsAsCutOutOnceItsMasksAreMade() {
        // Until its masks are made the clip draws whole.
        val waiting = photo("waiting").copy(cutout = RenderCutout(Cutout(), null))
        assertTrue(overClip(waiting))
        val file = File(folder.root, "person.masks")
        CutoutMasks.Writer(file).apply {
            add(0, ByteArray(CutoutMasks.SIZE * CutoutMasks.SIZE))
            finish()
        }
        CutoutMasks.open(file)!!.use { masks ->
            val cut = photo("cut").copy(cutout = RenderCutout(Cutout(), masks))
            assertFalse(overClip(cut))
        }
    }

    @Test
    fun eachMosaicCellHasAFillOfItsOwn() {
        fun inCell(id: String, left: Float) = photo(id).copy(cell = CellRect(left, 0f, 0.5f, 1f))
        val plan = timeline(
            RenderLayer(listOf(inCell("left", 0f))),
            RenderLayer(listOf(inCell("right", 0.5f), inCell("left above", 0f))),
            RenderLayer(listOf(photo("whole"))),
        )
        assertEquals(listOf("whole", "left", "right"), ids(plan).map { it.first })
    }

    private fun transition(from: RenderClip, to: RenderClip) = timeline(
        RenderLayer(
            listOf(from, to),
            transitions = listOf(
                RenderTransition("from", "to", 500_000, 1_000_000, "dissolve", Easing.Linear),
            ),
        ),
    )

    @Test
    fun fillsCrossFadeAcrossATransition() {
        val both = transition(photo("from"), photo("to", startUs = 1_000_000))
        assertEquals(listOf("from" to 1f, "to" to 0.25f), ids(both, 750_000))
        assertTrue(fills(both, 750_000).none { it.overClip })
        // Into a caption: the outgoing fill fades out.
        val intoCaption = transition(photo("from"), caption("to", startUs = 1_000_000))
        assertEquals(listOf("from" to 0.75f), ids(intoCaption, 750_000))
        // At the very start the incoming side has no share yet, so it has no fill.
        assertEquals(listOf("from" to 1f), ids(both, 500_000))
    }

    @Test
    fun aTransitionsSidesInTwoCellsFillEachAlone() {
        val from = photo("from").copy(cell = CellRect(0f, 0f, 1f, 0.5f))
        val to = photo("to", startUs = 1_000_000).copy(cell = CellRect(0f, 0.5f, 1f, 0.5f))
        assertEquals(listOf("from" to 0.75f, "to" to 0.25f), ids(transition(from, to), 750_000))
    }

    @Test
    fun aTextCardUnderAPhotoLeavesTheFillToThePhoto() {
        val plan = timeline(RenderLayer(listOf(card("card"))), RenderLayer(listOf(photo("photo"))))
        assertEquals(listOf("photo" to 1f), ids(plan))
    }

    @Test
    fun aClipAtOpacityZeroLeavesTheFillToTheNextLayer() {
        val plan = timeline(
            RenderLayer(listOf(photo("gone").copy(opacity = 0f))),
            RenderLayer(listOf(photo("next"))),
        )
        assertEquals(listOf("next" to 1f), ids(plan))
    }

    @Test
    fun aGestureInProgressChangesTheFillAsItChangesTheClip() {
        val plan = timeline(RenderLayer(listOf(photo("slid"))), RenderLayer(listOf(photo("next"))))
        val live = LiveEdits()
        live.setOpacity("slid", 0.5f)
        assertEquals(listOf("slid" to 1f), ids(plan, live = live))
        assertFalse(fills(plan, live = live).single().overClip)
        live.setOpacity("slid", 0f)
        assertEquals(listOf("next" to 1f), ids(plan, live = live))
        // A chroma key being set on the Cutout board.
        live.setOpacity("slid", 1f)
        live.setCutout("slid", Cutout(key = ChromaKey()))
        val keyed = timeline(
            RenderLayer(listOf(photo("slid").copy(cutout = RenderCutout(Cutout(), null)))),
        )
        assertFalse(fills(keyed, live = live).single().overClip)
    }
}
