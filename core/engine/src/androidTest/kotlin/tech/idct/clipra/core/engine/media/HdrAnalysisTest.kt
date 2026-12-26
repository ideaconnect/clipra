package tech.idct.clipra.core.engine.media

import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import tech.idct.clipra.core.engine.render.MediaSources
import tech.idct.clipra.core.engine.render.hdrSignal
import tech.idct.clipra.core.engine.render.videoFormat
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaRef
import java.io.File
import kotlin.math.abs

/**
 * Camera motion (#54), person masks (#50) and faces (#52) of videos that the system's retriever
 * doesn't read as Clipra does, and that have no proxy (#495, ADR 0010). `FaceTracksTest` holds
 * where a face is found in one. `scripts/goldens/hdr_cards.py` and `hdr_times.py` made the clips.
 *
 * Android 17 is where these tests prove something: its retriever gives the first 12 to 16 frames
 * of an HDR video, and none of a Dolby Vision one without a decoder for it, as on an emulator.
 * Android 10's reads them all.
 */
@RunWith(AndroidJUnit4::class)
class HdrAnalysisTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val dir = File(context.cacheDir, "hdr-analysis")
    private val cache = MediaCache(File(dir, "cache"))

    @Before
    fun emptyFolder() {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    @Test
    fun everyHdrCardIsSteadiedCutOutAndFollowed() {
        for (name in listOf("hlg", "pq", "hlg-dolby")) {
            val asset = video(name)
            assertEquals(name, 30, steadied(asset).size)

            val cutouts = Cutouts(context, cache)
            assertTrue(name, cutouts.prepare(asset))
            assertEquals(name, listed(asset), cutouts.masks(asset)!!.timesUs.toList())

            // The cards show no face: each of the ten samples says so.
            val samples = FaceTracks(context, cache).find(asset, whole(asset))
            assertEquals(name, 10, samples?.size)
        }
    }

    /** One with 15 frames ahead of its cut, below 0, and one its container turns upright. */
    @Test
    fun aCutHdrVideoAndATurnedOneKeepTheirTimesAndTheirShape() {
        val cut = video("trimmed")
        assertEquals(-500_000L, listed(cut).first())
        assertEquals(90, steadied(cut).size)

        val turned = video("portrait")
        assertTrue(turned.displaySize.let { it.width < it.height })
        assertEquals(30, steadied(turned).size)
    }

    /** Its first track is Dolby Vision's, which the retriever takes, but nothing in it is HDR. */
    @Test
    fun aDolbyVisionVideoOverSdrHasAThumbnailAndIsSteadied() = runBlocking {
        val asset = video("sdr-dolby")
        // Without a second track the card is an SDR video like any other.
        MediaSources.read(context, asset.uri) {
            assertNull(videoFormat()!!.hdrSignal())
            val first = getTrackFormat(0).getString(MediaFormat.KEY_MIME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                assertEquals(MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION, first)
            }
        }

        assertNotNull(Thumbnails.thumbnail(context, asset, cache))
        assertNotNull(Thumbnails.filmstripFrame(context, asset, cache, 0))
        assertEquals(30, steadied(asset).size)
    }

    /**
     * A read may start at any frame, as Follow face's does at the clip's start. Frames 28, 29, 58
     * and 59 come after the key frame they lead in the file: a decoder that starts there leaves
     * them out.
     */
    @Test
    fun aReadStartsWithTheFrameItIsAskedFor() {
        val asset = video("open-groups")
        val greys = FrameReader.open(context, cache, asset).use { video ->
            assertEquals(90, video.count)
            (0 until 90 step 8).flatMap { video.read(it, 8) }.map { it.index to grey(it.picture) }
        }
        assertEquals((0 until 90).toList(), greys.map { it.first })
        greys.zipWithNext { (_, a), (i, b) -> assertTrue("frame $i", abs(a - b) > 15) }

        for (from in listOf(1, 17, 28, 29, 30, 31, 57, 58, 59, 60, 88)) {
            val part = FrameReader.open(context, cache, asset).use { it.read(from, 3) }
            val expected = (from until minOf(from + 3, 90)).toList()
            assertEquals("from $from", expected, part.map { it.index })
            for (frame in part) {
                val off = abs(grey(frame.picture) - greys[frame.index].second)
                assertTrue("from $from, frame ${frame.index}: $off off", off <= 3)
            }
        }
    }

    /**
     * Nothing to look at is a failure, not a video without a person or a shake: an empty file of
     * masks would count as made for good.
     */
    @Test
    fun anHdrVideoWithoutAPictureThatDecodesFails() {
        for ((name, spoil) in listOf(
            "settings" to ::withoutSettings,
            "frames" to ::withoutFrames,
        )) {
            val whole = video("hlg")
            val file = File(dir, "$name.mp4")
            file.writeBytes(spoil(File(Uri.parse(whole.uri).path!!).readBytes()))
            val asset = whole.copy(id = name, uri = Uri.fromFile(file).toString())

            val stabilizer = Stabilizer(context, cache)
            assertFalse(name, stabilizer.prepare(asset))
            assertEquals(setOf(name), stabilizer.failed.value)
            assertFalse(name, cache.stabilize(asset.id).exists())
            val cutouts = Cutouts(context, cache)
            assertFalse(name, cutouts.prepare(asset))
            assertEquals(setOf(name), cutouts.failed.value)
            assertFalse(name, cache.cutout(asset.id).exists())
            val faces = runCatching { FaceTracks(context, cache).find(asset, whole(asset)) }
            assertNull(name, faces.getOrNull())
        }
    }

    /** The steps into [asset]'s frames: one at each time its file lists, of the upright picture. */
    private fun steadied(asset: MediaAsset): List<Long> {
        val stabilizer = Stabilizer(context, cache)
        assertTrue(asset.id, stabilizer.prepare(asset))
        val motion = stabilizer.motion(asset)!!
        val shown = asset.displaySize
        assertEquals(asset.id, shown.width.toFloat() / shown.height, motion.aspect, 0.01f)
        val times = motion.steps.map { it.timeUs }
        assertEquals(asset.id, listed(asset), times)
        return times
    }

    private fun listed(asset: MediaAsset): List<Long> =
        FrameTimes.of(context, asset.uri).let { times -> List(times.size) { times.at(it, 0) } }

    private fun whole(asset: MediaAsset) =
        Clip("v", ClipType.Video, 0, asset.durationUs, MediaRef(asset.id, 0, asset.durationUs))

    /** The clip [name], small enough to be edited without a proxy. */
    private fun video(name: String): MediaAsset {
        val file = File(dir, "$name.mp4")
        instrumentation.context.assets.open("golden/hdr/$name.mp4").use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return MediaInspector.inspect(context, Uri.fromFile(file)).copy(id = name)
            .also { assertFalse(ProxyGenerator.needsProxy(it)) }
    }

    /** The H.264 file [bytes] with its parameter sets (in `avcC`) overwritten. */
    private fun withoutSettings(bytes: ByteArray): ByteArray {
        val settings = bytes.after("avcC") + 8
        return bytes.copyOf().apply { fill(0x55, settings, settings + 16) }
    }

    /** The file [bytes] with every frame's data zeroed; its frames come last. */
    private fun withoutFrames(bytes: ByteArray): ByteArray =
        bytes.copyOf().apply { fill(0, bytes.after("mdat"), size) }

    private fun ByteArray.after(box: String): Int {
        val name = box.toByteArray()
        return (0..size - name.size).first { i -> name.indices.all { this[i + it] == name[it] } } +
            name.size
    }

    private fun grey(picture: Bitmap): Int =
        Color.green(picture.getPixel(picture.width / 2, picture.height / 2))
}
