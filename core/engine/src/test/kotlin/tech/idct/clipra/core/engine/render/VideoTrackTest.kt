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
import org.junit.Assert.assertNull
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
 * Which video track is read (#493). From Android 11 on, an iPhone's HDR video is listed with a
 * Dolby Vision track, for which many phones have no decoder, and then its base layer.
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

    /** A file for which the extractor lists tracks of [types]; its pictures are HLG. */
    private fun file(vararg types: String): File {
        val file = folder.newFile().apply { writeText("no movie") }
        for (type in types) {
            val format = if (type == AAC) {
                MediaFormat.createAudioFormat(type, 48_000, 1)
            } else {
                MediaFormat.createVideoFormat(type, 1920, 1080).apply {
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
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
        const val BUFFER = 4_096
    }
}
