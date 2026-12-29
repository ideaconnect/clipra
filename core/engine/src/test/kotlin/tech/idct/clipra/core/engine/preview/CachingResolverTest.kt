package tech.idct.clipra.core.engine.preview

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tech.idct.clipra.core.engine.render.MediaResolver
import tech.idct.clipra.core.engine.render.ProjectRender
import tech.idct.clipra.core.engine.render.RenderSource
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.TextSpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The preview's photos and texts (#534): each is made once and kept, up to a limit, while the
 * timeline is built again at every edit, and the next photo is made in the background.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CachingResolverTest {
    /** What the background was given to do; nothing of it runs by itself. */
    private val queue = ArrayDeque<Runnable>()
    private val queued = Executor { queue += it }

    private val inner = Pictures()
    private val background = Executors.newSingleThreadExecutor()

    @After
    fun tearDown() {
        background.shutdownNow()
    }

    /** Hands out new bitmaps of [width] × [height] and notes what it was asked. */
    private class Pictures(private val width: Int = 40, private val height: Int = 30) :
        MediaResolver {
        val decoded = CopyOnWriteArrayList<String>()
        val opened = mutableListOf<String>()
        val texts = mutableListOf<String>()

        /** Photos that can't be opened. */
        val missing = mutableSetOf<String>()

        /** A decode waits here once it has begun. */
        var gate = CountDownLatch(0)

        override fun source(asset: MediaAsset): String? {
            opened += asset.id
            return asset.uri.takeIf { asset.id !in missing }
        }

        override fun image(asset: MediaAsset): Bitmap {
            decoded += asset.id
            gate.await(10, TimeUnit.SECONDS)
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }

        override fun text(spec: TextSpec, card: Boolean, width: Int, height: Int): Bitmap {
            texts += spec.text
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
    }

    private fun photo(id: String, uri: String = "file:///$id.jpg") =
        MediaAsset(id, uri, MediaKind.Photo)

    /** [photos] one after the other, a second each. */
    private fun project(photos: List<MediaAsset>) = Project(
        id = "p",
        name = "Photos",
        media = photos,
        layers = listOf(
            Layer(
                "L1",
                clips = photos.mapIndexed { i, photo ->
                    val source = MediaRef(photo.id, 0, 0)
                    Clip(photo.id, ClipType.Photo, i * 1_000_000L, 1_000_000, source)
                },
            ),
        ),
    )

    private fun build(project: Project, media: MediaResolver) =
        ProjectRender.timeline(project, media, 540, 960).layers.single().clips

    private fun firstDrawn(project: Project, media: MediaResolver) =
        build(project, media).first().source as RenderSource.Drawn

    @Test
    fun aPhotoIsKeptForTheNextBuild() {
        val media = CachingResolver(inner, PictureCache(queued))
        val project = project(listOf(photo("a")))
        val first = firstDrawn(project, media).use { it }!!
        assertFalse(first.isRecycled)
        val second = firstDrawn(project, media).use { it }
        assertSame(first, second)
        assertFalse(first.isRecycled)
        assertEquals(listOf("a"), inner.decoded)
    }

    @Test
    fun aTextIsKeptForTheNextBuildUntilItChanges() {
        val media = CachingResolver(inner, PictureCache(queued))
        fun card(text: String) = Project(
            id = "p",
            name = "Texts",
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        Clip("t", ClipType.TextCard, 0, 3_000_000, text = TextSpec(text)),
                    ),
                ),
            ),
        )
        val first = firstDrawn(card("Day one"), media).use { it }!!
        assertSame(first, firstDrawn(card("Day one"), media).use { it })
        assertFalse(first.isRecycled)
        assertEquals(listOf("Day one"), inner.texts)
        firstDrawn(card("Day two"), media).use { it }
        assertEquals(listOf("Day one", "Day two"), inner.texts)
    }

    @Test
    fun thePicturesStayUnderTheLimitAndADroppedOneIsDecodedAgain() {
        val large = Pictures(PHOTO_WIDTH, PHOTO_HEIGHT)
        val pictures = PictureCache(queued)
        val media = CachingResolver(large, pictures)
        repeat(30) {
            media.image(photo("$it"))
            assertTrue("${pictures.bytes} at $it", pictures.bytes in 1..128 * 1024 * 1024)
        }
        media.image(photo("29"))
        assertEquals(30, large.decoded.size)
        // The first one went long ago.
        media.image(photo("0"))
        assertEquals(31, large.decoded.size)
    }

    @Test
    fun theNinePhotosOfAMosaicAreDecodedOnce() {
        val large = Pictures(PHOTO_WIDTH, PHOTO_HEIGHT)
        val media = CachingResolver(large, PictureCache(queued))
        repeat(3) { repeat(9) { media.image(photo("$it")) } }
        assertEquals(List(9) { "$it" }, large.decoded)
    }

    @Test
    fun aDroppedPictureIsNotRecycled() {
        // Room for one of the 40 × 30 pictures.
        val media = CachingResolver(inner, PictureCache(queued, maxBytes = 40 * 30 * 4))
        val held = media.image(photo("a"))!!
        media.image(photo("b"))
        assertTrue(held !== media.image(photo("a")))
        // The GL thread may still be uploading it.
        assertFalse(held.isRecycled)
    }

    @Test
    fun aTextIsKeptPerSizeAndAsTextOrAsCard() {
        val media = CachingResolver(inner, PictureCache(queued))
        val spec = TextSpec("Day one")
        fun text(width: Int, height: Int, card: Boolean = false) =
            media.text(spec, card, width, height)!!

        val text = text(540, 960)
        assertSame(text, text(540, 960))
        assertTrue(text !== text(540, 960, card = true))
        // Scaled up, then in a square project and in a wide one.
        for ((width, height) in listOf(810 to 1440, 540 to 540, 960 to 540)) {
            assertEquals(width to height, text(width, height).let { it.width to it.height })
        }
    }

    @Test
    fun aPhotoFoundAgainElsewhereIsReadFromThere() {
        val media = CachingResolver(inner, PictureCache(queued))
        val old = media.image(photo("a", "file:///old.jpg"))
        val new = media.image(photo("a", "file:///new.jpg"))
        assertTrue(old !== new)
        assertEquals(listOf("a", "a"), inner.decoded)
    }

    @Test
    fun aPhotoThatOpenedIsNotOpenedAtEveryBuild() {
        val media = CachingResolver(inner, PictureCache(queued))
        val project = project(List(12) { photo("$it") })
        repeat(4) { assertEquals(12, build(project, media).size) }
        assertEquals(List(12) { "$it" }, inner.opened)
    }

    @Test
    fun aMissingPhotoIsBackAtTheFirstBuildAfterItOpens() {
        val media = CachingResolver(inner, PictureCache(queued))
        val project = project(listOf(photo("a")))
        inner.missing += "a"
        assertEquals(0, build(project, media).size)
        inner.missing.clear()
        assertEquals(1, build(project, media).size)
    }

    @Test
    fun aPhotoMadeAheadIsThereWhenItShows() {
        val media = CachingResolver(inner, PictureCache(queued))
        val drawn = firstDrawn(project(listOf(photo("a"))), media)
        val prepare = drawn.prepare!!
        prepare()
        assertEquals(emptyList<String>(), inner.decoded)
        queue.removeFirst().run()
        assertEquals(listOf("a"), inner.decoded)
        assertEquals(40, drawn.use { it.width })
        assertEquals(listOf("a"), inner.decoded)
        // It is there: nothing to do in the background.
        prepare()
        assertTrue(queue.isEmpty())
    }

    @Test
    fun aPhotoAskedForWhileTheBackgroundDecodesItIsWaitedFor() {
        val media = CachingResolver(inner, PictureCache(background))
        inner.gate = CountDownLatch(1)
        media.prepareImage(photo("a"))
        waitUntil { inner.decoded.size == 1 }

        val got = CompletableFuture<Bitmap?>()
        val asker = thread { got.complete(media.image(photo("a"))) }
        // It waits for the background, or, wrongly, in a decode of its own.
        waitUntil { asker.state in WAITING }
        inner.gate.countDown()
        assertEquals(40, got.get(10, TimeUnit.SECONDS)?.width)
        assertEquals(listOf("a"), inner.decoded)
        assertSame(got.get(), media.image(photo("a")))
    }

    @Test
    fun aPhotoThatOnlyWaitsForTheBackgroundIsDecodedByWhoeverNeedsIt() {
        val media = CachingResolver(inner, PictureCache(queued))
        media.prepareImage(photo("a"))
        val got = CompletableFuture<Bitmap?>()
        thread(isDaemon = true) { got.complete(media.image(photo("a"))) }
        assertEquals(40, got.get(10, TimeUnit.SECONDS)?.width)
        // Its turn in the background comes later, and there is nothing left to do.
        queue.removeFirst().run()
        assertEquals(listOf("a"), inner.decoded)
    }

    @Test
    fun aReleasedPreviewMakesNothingAhead() {
        val media = CachingResolver(inner, PictureCache(background))
        background.shutdownNow()
        media.prepareImage(photo("a"))
        assertEquals(emptyList<String>(), inner.decoded)
        // A frame still being drawn gets its picture.
        assertEquals(40, media.image(photo("a"))?.width)
    }

    @Test
    fun onlyAPhotoIsMadeAhead() {
        val media = CachingResolver(inner, PictureCache(queued))
        val card = Clip("t", ClipType.TextCard, 0, 3_000_000, text = TextSpec("Day one"))
        val project =
            Project(id = "p", name = "p", layers = listOf(Layer("L1", clips = listOf(card))))
        assertNull(firstDrawn(project, media).prepare)
    }

    private fun waitUntil(done: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!done()) {
            assertTrue("not within 10 s", System.nanoTime() < end)
            Thread.sleep(1)
        }
    }

    private companion object {
        /** A 12-megapixel photo, 4032 × 3024, at preview size. */
        const val PHOTO_WIDTH = 2016
        const val PHOTO_HEIGHT = 1512

        val WAITING = setOf(Thread.State.WAITING, Thread.State.TIMED_WAITING)
    }
}
