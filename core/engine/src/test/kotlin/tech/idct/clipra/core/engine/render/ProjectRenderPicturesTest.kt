package tech.idct.clipra.core.engine.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.ProjectMediaResolver
import tech.idct.clipra.core.model.Animation
import tech.idct.clipra.core.model.Animations
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Keyframe
import tech.idct.clipra.core.model.Keyframed
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Transform
import tech.idct.clipra.core.model.Transition
import java.io.File

/**
 * Photos and still texts are made when they show, not while the timeline is built (#534): 60
 * photos decoded at once were 0.7 GB in a 1080p export and 2.9 GB in a 4K one. The export's own
 * resolver reads real files here.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProjectRenderPicturesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val root = File(context.cacheDir, "pictures-test")
    private val media by lazy {
        val cache = MediaCache(File(root, "cache"))
        Recording(ProjectMediaResolver(context, cache, forExport = true, maxImageSide = 1920))
    }

    @Before
    fun setUp() {
        root.mkdirs()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    /** Notes the photos decoded and the size of every text drawn. */
    private class Recording(private val inner: MediaResolver) : MediaResolver by inner {
        val decoded = mutableListOf<String>()
        val texts = mutableListOf<Pair<Int, Int>>()

        override fun image(asset: MediaAsset): Bitmap? {
            decoded += asset.id
            return inner.image(asset)
        }

        override fun text(spec: TextSpec, card: Boolean, width: Int, height: Int): Bitmap? {
            texts += width to height
            return inner.text(spec, card, width, height)
        }

        override fun animatedText(
            spec: TextSpec,
            card: Boolean,
            width: Int,
            height: Int,
            motion: Animations.TextMotion,
        ): Bitmap? {
            texts += width to height
            return inner.animatedText(spec, card, width, height, motion)
        }
    }

    private fun photo(id: String, file: File) =
        MediaAsset(id, Uri.fromFile(file).toString(), MediaKind.Photo)

    /** A 40 × 30 picture. */
    private fun picture() = File(root, "photo.png").also { file ->
        val bitmap = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.RED)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** [photos] one after the other on L1, 3 s each. */
    private fun project(photos: List<MediaAsset>) = Project(
        id = "p",
        name = "Photos",
        media = photos,
        layers = listOf(
            Layer(
                "L1",
                clips = photos.mapIndexed { i, photo ->
                    val source = MediaRef(photo.id, 0, 0)
                    Clip("clip-${photo.id}", ClipType.Photo, i * 3_000_000L, 3_000_000, source)
                },
            ),
        ),
    )

    private fun layer(project: Project) =
        ProjectRender.timeline(project, media, 1080, 1920).layers.single()

    private fun RenderClip.drawn() = source as RenderSource.Drawn

    @Test
    fun buildingDecodesNoPhotoAndDrawingAClipDecodesItsOwn() {
        val file = picture()
        val clips = layer(project(List(60) { photo("$it", file) })).clips
        assertEquals(60, clips.size)
        assertEquals(emptyList<String>(), media.decoded)

        assertEquals(40 to 30, clips[7].drawn().use { it.width to it.height })
        assertEquals(listOf("7"), media.decoded)
    }

    @Test
    fun aMissingPhotoIsLeftOutWithTheTransitionsBesideIt() {
        val file = picture()
        val photos = listOf(
            photo("a", file),
            photo("gone", File(root, "gone.png")),
            photo("b", file),
            photo("c", file),
        )
        val dissolves = listOf(3_000_000L, 6_000_000L, 9_000_000L).map {
            Transition("at-$it", "L1", it, "dissolve", 1_000_000)
        }
        val layer = layer(project(photos).copy(transitions = dissolves))
        assertEquals(listOf("clip-a", "clip-b", "clip-c"), layer.clips.map { it.id })
        // The one between b and c, further on.
        assertEquals(
            listOf("clip-b" to "clip-c"),
            layer.transitions.map {
                it.fromClipId to
                    it.toClipId
            },
        )
    }

    @Test
    fun aFileThatOpensAndIsNoPictureDrawsNothing() {
        val text = File(root, "text.jpg").apply { writeText("not a picture") }
        val clip = layer(project(listOf(photo("text", text)))).clips.single()
        assertNull(clip.drawn().use { it.width })
        assertEquals(listOf("text"), media.decoded)
    }

    @Test
    fun theExportLetsGoOfAPictureOnceItIsUsedAndMakesNoneAhead() {
        val drawn = layer(project(listOf(photo("a", picture())))).clips.single().drawn()
        val used = drawn.use { bitmap ->
            assertTrue(!bitmap.isRecycled)
            bitmap
        }
        assertTrue(used!!.isRecycled)
        assertNull(drawn.prepare)
    }

    @Test
    fun buildingDrawsNoTextAndItsMovingPiecesAreAsLargeAsTheStillOne() {
        // Neither 1080 nor 1920 times this is a whole number.
        val scaled = Keyframed(Transform(scale = 1.3333f))
        val clips = listOf(
            Clip(
                "title",
                ClipType.Text,
                0,
                3_000_000,
                text = TextSpec("Day two"),
                transform = scaled,
                animation = Animation(enter = "typewriter"),
            ),
            Clip(
                "card",
                ClipType.TextCard,
                3_000_000,
                3_000_000,
                text = TextSpec("Lisbon"),
                transform = scaled,
            ),
        )
        val project = Project(id = "p", name = "Texts", layers = listOf(Layer("L1", clips = clips)))
        val rendered = layer(project).clips
        assertEquals(emptyList<Pair<Int, Int>>(), media.texts)

        val moving = rendered.first { it.id.startsWith("title#in") }
        val still = rendered.single { it.id == "title" }
        val card = rendered.single { it.id == "card" }
        for (piece in listOf(moving, still, card)) {
            assertEquals(1439 to 2559, piece.drawn().use { it.width to it.height })
        }
        assertEquals(List(3) { 1439 to 2559 }, media.texts)
    }

    @Test
    fun aTextIsDrawnAsLargeAsItsLargestKeyframeUpToTwiceTheFrame() {
        fun drawn(vararg scales: Float): Pair<Int, Int>? {
            val keyframes = scales.mapIndexed { i, scale ->
                Keyframe(i * 1_000_000L, Transform(scale = scale))
            }
            val clip = Clip(
                "title",
                ClipType.Text,
                0,
                3_000_000,
                text = TextSpec("Day one"),
                transform = Keyframed(Transform(), keyframes),
            )
            val layers = listOf(Layer("L1", clips = listOf(clip)))
            val rendered = layer(Project(id = "p", name = "Texts", layers = layers))
            return rendered.clips.single().drawn().use { it.width to it.height }
        }
        // The largest is neither the first nor the last.
        assertEquals(1620 to 2880, drawn(1f, 1.5f, 1.25f))
        assertEquals(2160 to 3840, drawn(1f, 3f))
    }

    @Test
    fun aClipComesUpAheadOfItsStartOrOfTheTransitionThatBringsItIn() {
        val file = picture()
        val dissolve = Transition("t", "L1", 6_000_000, "dissolve", 1_000_000)
        val photos = listOf("a", "b", "c").map { photo(it, file) }
        val layer = layer(project(photos).copy(transitions = listOf(dissolve)))
        fun comingUp(timeUs: Long) = layer.comingUp(timeUs, 1_000_000).map { it.id }

        assertEquals(emptyList<String>(), comingUp(1_999_999))
        assertEquals(listOf("clip-b"), comingUp(2_000_000))
        // On screen from here on.
        assertEquals(emptyList<String>(), comingUp(3_000_000))
        // The dissolve shows c from 5.5 s on, half a second before it starts.
        assertEquals(emptyList<String>(), comingUp(4_499_999))
        assertEquals(listOf("clip-c"), comingUp(4_500_000))
        assertEquals(emptyList<String>(), comingUp(5_500_000))

        val hidden = layer.copy(hidden = true)
        assertEquals(emptyList<RenderClip>(), hidden.comingUp(2_000_000, 1_000_000))
    }
}
