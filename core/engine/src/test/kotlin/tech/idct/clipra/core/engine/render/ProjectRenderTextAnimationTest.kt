package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.model.Animation
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.FrameRate
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.TextSpec

/**
 * How [ProjectRender] cuts an animating text (#33) into a piece per frame while it comes in and
 * goes out, over the lengths set for In and Out (#332). Text is a picture, so the resolver hands
 * out a bitmap (Robolectric's).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ProjectRenderTextAnimationTest {
    private val resolver = object : MediaResolver {
        override fun source(asset: MediaAsset): String? = null

        override fun image(asset: MediaAsset): Bitmap? = null

        override fun text(spec: TextSpec, card: Boolean, width: Int, height: Int): Bitmap =
            Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
    }

    private fun clipsOf(animation: Animation): List<RenderClip> {
        val title = Clip(
            "title",
            ClipType.Text,
            0,
            10_000_000,
            text = TextSpec("Day two"),
            animation = animation,
        )
        val project = Project(
            id = "p",
            name = "Lengths",
            format = Format(frameRate = FrameRate.Fps25),
            layers = listOf(Layer("L1", clips = listOf(title))),
        )
        return ProjectRender.timeline(project, resolver).layers.single().clips
    }

    @Test
    fun textComesInAndGoesOutAPiecePerFrameOverTheLengthsSet() {
        val clips = clipsOf(
            Animation(enter = "typewriter", exit = "fade", enterUs = 2_000_000, exitUs = 1_000_000),
        )
        // 2 s in and 1 s out at 25 fps, the still text between.
        assertEquals(50, clips.count { it.id.startsWith("title#in") })
        assertEquals(25, clips.count { it.id.startsWith("title#out") })
        val still = clips.single { it.id == "title" }
        assertEquals(2_000_000L, still.startUs)
        assertEquals(7_000_000L, still.durationUs)
        assertEquals(9_000_000L, clips.first { it.id.startsWith("title#out") }.startUs)
        // Every moment of the clip is drawn once.
        assertEquals(10_000_000L, clips.sumOf { it.durationUs })
    }

    @Test
    fun withNoLengthSetTextAnimatesForTheDefaultLength() {
        val clips = clipsOf(Animation(enter = "typewriter", exit = "fade"))
        // 0.6 s each way at 25 fps.
        assertEquals(15, clips.count { it.id.startsWith("title#in") })
        assertEquals(15, clips.count { it.id.startsWith("title#out") })
        val still = clips.single { it.id == "title" }
        assertEquals(600_000L, still.startUs)
        assertEquals(8_800_000L, still.durationUs)
    }
}
