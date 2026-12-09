package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.model.Background
import tech.idct.clipra.core.model.CaptionSpec
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Word

/**
 * What [ProjectRender] tells the compositor about the Blur background (#334): the timeline has
 * it only on Blur, and only videos and photos fill it. Text cards and text are pictures too, so
 * every picture here has a bitmap (Robolectric's).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ProjectRenderBlurTest {
    private val video =
        MediaAsset("v", "content://media/1", MediaKind.Video, durationUs = 10_000_000)
    private val photo = MediaAsset("p", "content://media/2", MediaKind.Photo)
    private val music =
        MediaAsset("m", "content://media/3", MediaKind.Audio, durationUs = 10_000_000)

    private val resolver = object : MediaResolver {
        override fun source(asset: MediaAsset): String = "/proxies/${asset.id}.mp4"

        override fun image(asset: MediaAsset): Bitmap = picture()

        override fun text(spec: TextSpec, card: Boolean, width: Int, height: Int): Bitmap =
            picture()
    }

    private fun picture() = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)

    private fun project(background: Background) = Project(
        id = "blur",
        name = "Blur",
        format = Format(background = background),
        media = listOf(video, photo, music),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip("video", ClipType.Video, 0, 1_000_000, MediaRef("v", 0, 1_000_000)),
                    Clip("photo", ClipType.Photo, 1_000_000, 1_000_000, MediaRef("p", 0, 0)),
                    Clip("card", ClipType.TextCard, 2_000_000, 1_000_000, text = TextSpec("Hi")),
                    Clip("text", ClipType.Text, 3_000_000, 1_000_000, text = TextSpec("Hi")),
                ),
            ),
            Layer(
                "L2",
                clips = listOf(
                    Clip(
                        "caption",
                        ClipType.Caption,
                        0,
                        1_000_000,
                        caption = CaptionSpec(listOf(Word("Hi", 0, 500_000)), highlight = false),
                    ),
                    Clip("fx", ClipType.Adjustment, 1_000_000, 1_000_000),
                    Clip(
                        "music",
                        ClipType.Audio,
                        2_000_000,
                        1_000_000,
                        MediaRef("m", 0, 1_000_000),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun onlyABlurProjectHasTheBlurredFill() {
        assertTrue(ProjectRender.timeline(project(Background.Blur), resolver).blurredFill)
        for (colour in listOf(Background.Black, Background.White, Background.Yellow)) {
            assertFalse("$colour", ProjectRender.timeline(project(colour), resolver).blurredFill)
        }
    }

    @Test
    fun onlyVideosAndPhotosFill() {
        val timeline = ProjectRender.timeline(project(Background.Blur), resolver)
        val clips = timeline.layers.flatMap { it.clips }.associateBy { it.id }
        // Every clip is there, the pictures with their bitmaps.
        assertEquals(
            setOf("video", "photo", "card", "text", "caption", "fx", "music"),
            clips.keys,
        )
        assertTrue(clips.getValue("card").source is RenderSource.Image)
        assertTrue(clips.getValue("text").source is RenderSource.Image)
        assertEquals(
            mapOf(
                "video" to true,
                "photo" to true,
                "card" to false,
                "text" to false,
                "caption" to false,
                "fx" to false,
                "music" to false,
            ),
            clips.mapValues { it.value.fills },
        )
    }
}
