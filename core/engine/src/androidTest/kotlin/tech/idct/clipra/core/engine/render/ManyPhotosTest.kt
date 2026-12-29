package tech.idct.clipra.core.engine.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.opengl.GLES20
import android.os.Debug
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import tech.idct.clipra.core.engine.export.ExportRenderer
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.MediaInspector
import tech.idct.clipra.core.engine.media.ProjectMediaResolver
import tech.idct.clipra.core.engine.media.Thumbnails
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.core.model.export.ExportSettings
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Projects with many photos (#534): each photo is decoded when it shows and let go of once it is a
 * texture, so 60 of them take no more memory than one. Decoded together they took 49 MB each in a
 * 4K export, and Android ended the app. The tests measure the heap rather than wait for that, since
 * a device with more memory would live through it.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class ManyPhotosTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val dir = File(context.cacheDir, "many-photos")
    private val cache = MediaCache(File(dir, "cache"))
    private val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
    private val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)

    @Before
    fun setUp() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun aFrameOfEachOfSixtyTurnedPhotosTakesTheMemoryOfOne() {
        val file = turnedPhoto()
        val media = ProjectMediaResolver(context, cache, forExport = true, maxImageSide = 3840)
        val project = project(List(60) { asset("$it", file) }, 1_000_000)
        val timeline = ProjectRender.timeline(project, media, 2160, 3840)

        val base = nativeHeap()
        var most = 0L
        compose(timeline, List(60) { it * 1_000_000L + 500_000 }) { timeUs ->
            most = maxOf(most, Debug.getNativeHeapAllocatedSize() - base)
            assertTrue("${most / MB} MB more at $timeUs", most < 150 * MB)
            // The file's upper half is red. Turned to the right, that is the right half.
            assertEquals("left at $timeUs", Color.BLUE, colourAt(540, 1920))
            assertEquals("right at $timeUs", Color.RED, colourAt(1620, 1920))
        }
        Log.i(TAG, "a frame of each of 60 turned photos: at most ${most / MB} MB more")
    }

    /**
     * Turning a photo makes a second bitmap, and the first one has to go at once. Left to the
     * garbage collector, how many of them pile up depends on when it runs: 1 to 10 of 60.
     */
    @Test
    fun aTurnedPhotoLeavesOnlyTheTurnedBitmap() {
        val uri = Uri.fromFile(turnedPhoto())
        val base = nativeHeap()
        val turned = Thumbnails.decodePhoto(context, uri, maxSide = WIDTH)!!
        val more = Debug.getNativeHeapAllocatedSize() - base
        assertEquals(HEIGHT to WIDTH, turned.width to turned.height)
        val size = turned.allocationByteCount
        turned.recycle()
        assertTrue("$more bytes more for a bitmap of $size", more < size * 3L / 2)
    }

    /**
     * A Display P3 photo is drawn into an sRGB bitmap (#532). The decoded one has to go at once,
     * and the drawn one as soon as the caller recycles it, which frees nothing while the canvas
     * that drew it still holds its pixels.
     */
    @Test
    fun anUprightDisplayP3PhotoLeavesOnlyItsSrgbBitmap() =
        assertLeavesOnlyItsBitmap(photo(WIDTH, HEIGHT, p3), WIDTH to HEIGHT)

    /** Turned, the drawn bitmap is replaced by the turned one, and goes at once as well. */
    @Test
    fun aTurnedDisplayP3PhotoLeavesOnlyItsSrgbBitmap() =
        assertLeavesOnlyItsBitmap(turnedPhoto(p3), HEIGHT to WIDTH)

    @Test
    fun sixtyPhotosExportIn4K() = runBlocking {
        val file = photo(WIDTH, HEIGHT)
        val project = project(List(60) { asset("$it", file) }, 100_000)
        val base = nativeHeap()
        var most = 0L
        val done = AtomicBoolean(false)
        val watch = thread {
            while (!done.get()) {
                most = maxOf(most, Debug.getNativeHeapAllocatedSize() - base)
                Thread.sleep(5)
            }
        }
        val rendered = try {
            ExportRenderer(context, cache)
                .render(project, ExportSettings(resolution = Resolution.UHD), PauseGate()) {}
        } finally {
            done.set(true)
            watch.join()
        }
        Log.i(TAG, "60 photos in a 4K export: at most ${most / MB} MB more")
        assertTrue("${most / MB} MB more", most <= 300 * MB)
        assertEquals(2160 to 3840, rendered.width to rendered.height)
        assertEquals(0, rendered.leftOutClips)
        assertTrue(rendered.file.delete())
    }

    /**
     * The photo opens, so the check before the export finds nothing missing. The video after the
     * photos has no picture for its first 0.4 s, which doesn't make it one that is left out.
     */
    @Test
    fun theExportCountsAPhotoThatIsNoPictureAndNoVideoThatStartsLate() = runBlocking {
        val file = File(dir, "late.mp4")
        instrumentation.context.assets.open("golden/edits/late-picture-silent.mp4").use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        val late = MediaInspector.inspect(context, Uri.fromFile(file))
        val source = MediaRef(late.id, 0, 1_000_000)
        val clip = Clip("clip-late", ClipType.Video, 1_500_000, 1_000_000, source)
        val photos = withABrokenOne()
        val project = photos.copy(
            media = photos.media + late,
            layers = photos.layers + Layer("L2", clips = listOf(clip)),
        )
        val rendered = ExportRenderer(context, cache)
            .render(project, ExportSettings(resolution = Resolution.HD), PauseGate()) {}
        assertEquals(1, rendered.leftOutClips)
        assertTrue(rendered.file.delete())
    }

    @Test
    fun aPhotoThatIsNoPictureIsReadOnceWhileItShows() {
        val media = Recording(ProjectMediaResolver(context, cache, forExport = true, 960))
        val timeline = ProjectRender.timeline(withABrokenOne(), media, 540, 960)
        assertEquals(emptyList<String>(), media.read)
        val missing = mutableListOf<String>()
        val listener = object : LayerCompositor.Listener {
            override fun onFrameDrawn(presentationTimeUs: Long, drawTimeNs: Long) = Unit

            override fun onPictureMissing(clipId: String) {
                missing += clipId
            }
        }
        // Half a second of each at 30 frames a second.
        val shown = mutableListOf<Int>()
        compose(timeline, List(45) { it * 1_000_000L / 30 }, listener) {
            shown += colourAt(270, 720)
        }
        assertEquals(listOf("a", "broken", "b"), media.read)
        assertEquals(listOf("clip-broken"), missing)
        val photo = List(15) { Color.RED }
        assertEquals(photo + List(15) { Color.BLACK } + photo, shown)
    }

    /** As the preview plays, which keeps its pictures and makes the next one in the background. */
    @Test
    fun theNextPhotoIsMadeASecondAheadAndAskedForOnce() {
        val file = photo(WIDTH / 8, HEIGHT / 8)
        val media = object : Recording(ProjectMediaResolver(context, cache, false, 960)) {
            override val keepsPictures = true
        }
        val project = project(listOf("a", "b", "c").map { asset(it, file) }, 2_000_000)
        val timeline = ProjectRender.timeline(project, media, 540, 960)
        val asked = mutableListOf<Pair<Long, String>>()
        compose(timeline, List(60) { it * 100_000L }) { timeUs ->
            media.prepared.forEach { asked += timeUs to it }
            media.prepared.clear()
        }
        assertEquals(listOf(1_000_000L to "b", 3_000_000L to "c"), asked)
    }

    /** Notes which photos were read and which were asked for ahead. */
    private open class Recording(private val inner: MediaResolver) : MediaResolver by inner {
        val read = mutableListOf<String>()
        val prepared = mutableListOf<String>()

        override fun image(asset: MediaAsset): Bitmap? {
            read += asset.id
            return inner.image(asset)
        }

        override fun prepareImage(asset: MediaAsset) {
            prepared += asset.id
        }
    }

    /** A photo, a text file named .jpg and a photo, half a second each. */
    private fun withABrokenOne(): Project {
        val file = photo(WIDTH / 8, HEIGHT / 8)
        val text = File(dir, "text.jpg").apply { writeText("not a picture") }
        val assets = listOf(asset("a", file), asset("broken", text), asset("b", file))
        return project(assets, 500_000)
    }

    /** Decodes [file] and recycles the bitmap, as a caller does: only it takes memory, then none. */
    private fun assertLeavesOnlyItsBitmap(file: File, expected: Pair<Int, Int>) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        assertNotEquals(srgb, bounds.outColorSpace)
        val base = nativeHeap()
        val photo = Thumbnails.decodePhoto(context, Uri.fromFile(file), maxSide = WIDTH)!!
        val more = Debug.getNativeHeapAllocatedSize() - base
        assertEquals(expected, photo.width to photo.height)
        val size = photo.allocationByteCount
        assertTrue("$more bytes more for a bitmap of $size", more < size * 3L / 2)
        photo.recycle()
        val left = Debug.getNativeHeapAllocatedSize() - base
        assertTrue("$left bytes left of a bitmap of $size", left < size / 2)
    }

    /** A JPEG in [space], red in its upper half and blue in its lower one. */
    private fun photo(width: Int, height: Int, space: ColorSpace = srgb): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, true, space)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLUE)
        val red = Paint().apply { color = Color.RED }
        canvas.drawRect(0f, 0f, width.toFloat(), height / 2f, red)
        return File(dir, "photo.jpg").also { file ->
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            bitmap.recycle()
        }
    }

    /** A photo taken upright: the file lies on its side, and its EXIF orientation says to turn it. */
    private fun turnedPhoto(space: ColorSpace = srgb) = photo(WIDTH, HEIGHT, space).also { file ->
        ExifInterface(file.path).apply {
            val turned = ExifInterface.ORIENTATION_ROTATE_90.toString()
            setAttribute(ExifInterface.TAG_ORIENTATION, turned)
            saveAttributes()
        }
    }

    private fun asset(id: String, file: File) =
        MediaAsset(id, Uri.fromFile(file).toString(), MediaKind.Photo)

    /** [photos] one after the other on L1, each for [lengthUs]. */
    private fun project(photos: List<MediaAsset>, lengthUs: Long) = Project(
        id = "many-photos",
        name = "Many photos",
        media = photos,
        layers = listOf(
            Layer(
                "L1",
                clips = photos.mapIndexed { i, photo ->
                    val source = MediaRef(photo.id, 0, 0)
                    Clip("clip-${photo.id}", ClipType.Photo, i * lengthUs, lengthUs, source)
                },
            ),
        ),
    )

    /** What the native heap, where bitmaps are, holds once earlier tests' bitmaps are gone. */
    private fun nativeHeap(): Long {
        repeat(2) {
            System.gc()
            System.runFinalization()
        }
        return Debug.getNativeHeapAllocatedSize()
    }

    /**
     * The colour of the frame just drawn at [x] and [y], from the bottom left as GL counts, each
     * channel all or nothing: a JPEG's red isn't quite [Color.RED].
     */
    private fun colourAt(x: Int, y: Int): Int {
        val pixel = ByteBuffer.allocateDirect(4)
        GLES20.glReadPixels(x, y, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixel)
        GlUtil.checkGlError()
        fun channel(i: Int) = if (pixel.get(i).toInt() and 0xFF > 128) 255 else 0
        return Color.rgb(channel(0), channel(1), channel(2))
    }

    /** The frames of [timeline] at [times] from one compositor; [drawn] follows each. */
    private fun compose(
        timeline: RenderTimeline,
        times: List<Long>,
        listener: LayerCompositor.Listener? = null,
        drawn: (timeUs: Long) -> Unit,
    ) {
        val display = GlUtil.getDefaultEglDisplay()
        val eglContext = GlUtil.createEglContext(display)
        GlUtil.createFocusedPlaceholderEglSurface(eglContext, display)
        try {
            val program = LayerCompositor(timeline, listener).toGlShaderProgram(context, false)
                as BaseGlShaderProgram
            val texture = GlUtil.createTexture(timeline.width, timeline.height, false)
            val fbo = GlUtil.createFboForTexture(texture)
            try {
                program.configure(16, 16)
                for (timeUs in times) {
                    val (width, height) = timeline.width to timeline.height
                    GlUtil.focusFramebufferUsingCurrentContext(fbo, width, height)
                    program.drawFrame(0, timeUs)
                    drawn(timeUs)
                }
            } finally {
                program.release()
                GlUtil.deleteFbo(fbo)
                GlUtil.deleteTexture(texture)
            }
        } finally {
            GlUtil.destroyEglContext(display, eglContext)
        }
    }

    private companion object {
        const val TAG = "ManyPhotos"
        const val MB = 1_000_000L

        /** A 12-megapixel photo: 49 MB decoded. */
        const val WIDTH = 4032
        const val HEIGHT = 3024
    }
}
