package tech.idct.clipra.core.engine.render

import android.content.Context
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import tech.idct.clipra.core.model.HdrSignal
import tech.idct.clipra.core.model.HdrTransfer
import java.io.File
import java.nio.ByteBuffer

/**
 * Which video track is read (#493), and whether the system's retriever reads the same (#495). From
 * Android 11 on, an iPhone's HDR video is listed with a Dolby Vision track, for which many phones
 * have no decoder, and then its base layer.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class VideoTrackTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun theBaseLayerAfterDolbyVisionIsRead() = assertEquals(1, chosen(DOLBY_VISION, HEVC))

    @Test
    fun theBaseLayerBeforeDolbyVisionIsRead() = assertEquals(0, chosen(HEVC, DOLBY_VISION))

    @Test
    fun anAvcBaseLayerIsReadPastTheSound() = assertEquals(2, chosen(AAC, DOLBY_VISION, AVC))

    @Test
    fun dolbyVisionAloneIsRead() = assertEquals(0, chosen(DOLBY_VISION))

    @Test
    fun aSingleVideoTrackIsRead() = assertEquals(0, chosen(HEVC))

    @Test
    fun theFirstOfTwoOtherVideoTracksIsRead() = assertEquals(0, chosen(HEVC, AVC))

    @Test
    fun aFileWithoutPictureHasNoVideoTrack() = assertNull(chosen(AAC))

    @Test
    fun theRetrieverReadsAnSdrVideo() {
        assertTrue(retrieverReads(HEVC to null))
        assertTrue(retrieverReads(AVC to SDR))
        // Its first video track counts, not its first track.
        assertTrue(retrieverReads(AAC to null, AVC to SDR))
        // Clipra reads the first of the two as well.
        assertTrue(retrieverReads(AVC to SDR, HEVC to HLG))
    }

    @Test
    fun theRetrieverDoesNotReadAnHdrVideo() {
        assertFalse(retrieverReads(HEVC to HLG))
        assertFalse(retrieverReads(HEVC to PQ))
        assertFalse(retrieverReads(AAC to null, AVC to HLG))
    }

    /** It takes the Dolby Vision track, whatever is in the base layer. */
    @Test
    fun theRetrieverDoesNotReadABaseLayerAfterDolbyVision() {
        assertFalse(retrieverReads(DOLBY_VISION to HLG, HEVC to HLG))
        assertFalse(retrieverReads(DOLBY_VISION to null, AVC to SDR))
        assertFalse(retrieverReads(AAC to null, DOLBY_VISION to null, AVC to SDR))
    }

    @Test
    fun theRetrieverReadsAnSdrBaseLayerBeforeDolbyVision() {
        assertTrue(retrieverReads(AVC to SDR, DOLBY_VISION to null))
        assertFalse(retrieverReads(HEVC to HLG, DOLBY_VISION to HLG))
    }

    /** The one track there is, for both. */
    @Test
    fun dolbyVisionAloneIsReadByTheRetrieverUnlessItIsHdr() {
        assertTrue(retrieverReads(DOLBY_VISION to null))
        assertFalse(retrieverReads(DOLBY_VISION to PQ))
    }

    /** Neither reads a picture of it. */
    @Test
    fun aFileWithoutPictureIsLeftToTheRetriever() {
        assertTrue(retrieverReads(AAC to null))
        assertTrue(retrieverReads())
    }

    @Test
    fun aVideoFrameSourceDecodesTheBaseLayerAsHdr() {
        // The decoder's type and the type of the format it was configured with.
        val configured = mutableListOf<Pair<String, String?>>()
        for (type in listOf(DOLBY_VISION, HEVC)) {
            val codec = object : ShadowMediaCodec.CodecConfig.Codec {
                override fun process(input: ByteBuffer, output: ByteBuffer) = Unit

                override fun onConfigured(
                    format: MediaFormat,
                    surface: Surface?,
                    crypto: MediaCrypto?,
                    flags: Int,
                ) {
                    configured += type to format.getString(MediaFormat.KEY_MIME)
                }
            }
            ShadowMediaCodec.addDecoder(type, ShadowMediaCodec.CodecConfig(BUFFER, BUFFER, codec))
        }

        val path = file(DOLBY_VISION, HEVC).path
        val video = VideoFrameSource(context, path, Handler(Looper.getMainLooper()))
        val hdr = video.hdr
        video.release()

        assertEquals(HdrSignal(HdrTransfer.Hlg, bt2020 = true), hdr)
        assertEquals(listOf(HEVC to HEVC), configured)
    }

    /** The track `videoTrack()` picks of a file with tracks of [types], in this order. */
    private fun chosen(vararg types: String): Int? =
        MediaSources.read(context, file(*types).path) { videoTrack() }

    /** The rule for a file with [tracks], each a type and the transfer it names, in this order. */
    private fun retrieverReads(vararg tracks: Pair<String, Int?>): Boolean =
        MediaSources.read(context, file(tracks.asList()).path) { retrieverReads() }

    /** A file for which the extractor lists tracks of [types]; its pictures are HLG. */
    private fun file(vararg types: String): File = file(types.map { it to HLG })

    private fun file(tracks: List<Pair<String, Int?>>): File {
        val file = folder.newFile().apply { writeText("no movie") }
        for ((type, transfer) in tracks) {
            val format = if (type == AAC) {
                MediaFormat.createAudioFormat(type, 48_000, 1)
            } else {
                MediaFormat.createVideoFormat(type, 1920, 1080).apply {
                    transfer?.let { setInteger(MediaFormat.KEY_COLOR_TRANSFER, it) }
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                }
            }
            ShadowMediaExtractor.addTrack(DataSource.toDataSource(file.path), format, ByteArray(8))
        }
        return file
    }

    private companion object {
        const val DOLBY_VISION = MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION
        const val HEVC = MediaFormat.MIMETYPE_VIDEO_HEVC
        const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC
        const val AAC = MediaFormat.MIMETYPE_AUDIO_AAC
        const val HLG = MediaFormat.COLOR_TRANSFER_HLG
        const val PQ = MediaFormat.COLOR_TRANSFER_ST2084
        const val SDR = MediaFormat.COLOR_TRANSFER_SDR_VIDEO
        const val BUFFER = 4_096
    }
}
