package tech.idct.clipra.core.engine.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaFormat
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import java.io.File

/**
 * Which videos' stills the system's retriever is asked for (#495, ADR 0010). It has one of every
 * file here, and there is no decoder and no GL, so a still that isn't left to it comes to nothing.
 * `ThumbnailsTest` and `HdrAnalysisTest` have them drawn on a device.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class RetrievedStillsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cache by lazy { MediaCache(folder.newFolder("cache")) }

    @Test
    fun anSdrVideosStillIsTheRetrievers() = assertNotNull(still(video("sdr", AVC to null)))

    @Test
    fun anHdrVideosIsNot() = assertNull(still(video("hlg", AVC to HLG)))

    /** The retriever would ask for a Dolby Vision decoder. */
    @Test
    fun aDolbyVisionVideosOverSdrIsNot() =
        assertNull(still(video("dolby", DOLBY_VISION to null, AVC to null)))

    @Test
    fun theOneOfAnHdrVideosProxyIs() {
        val asset = video("proxied", AVC to HLG)
        val proxy = cache.proxy(asset.id).apply { parentFile!!.mkdirs() }
        list(proxy, listOf(AVC to null))

        assertNotNull(still(asset))
    }

    private fun still(asset: MediaAsset): Bitmap? =
        runBlocking { Thumbnails.still(context, asset, cache, 0, SIDE) }

    private fun video(name: String, vararg tracks: Pair<String, Int?>): MediaAsset {
        val file = File(folder.root, "$name.mp4")
        list(file, tracks.asList())
        val uri = Uri.fromFile(file).toString()
        return MediaAsset(name, uri, MediaKind.Video, "$name.mp4", 1_000_000, SIDE, SIDE)
    }

    /** Has the extractor list [tracks] in [file], each a type and the transfer it names. */
    private fun list(file: File, tracks: List<Pair<String, Int?>>) {
        file.writeText("no movie")
        for ((type, transfer) in tracks) {
            val format = MediaFormat.createVideoFormat(type, SIDE, SIDE)
            transfer?.let { format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, it) }
            ShadowMediaExtractor.addTrack(DataSource.toDataSource(file.path), format, ByteArray(8))
        }
        val link = DataSource.toDataSource(context, Uri.fromFile(file))
        val picture = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        ShadowMediaMetadataRetriever.addScaledFrame(link, 0, SIDE, SIDE, picture)
    }

    private companion object {
        const val DOLBY_VISION = MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION
        const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC
        const val HLG = MediaFormat.COLOR_TRANSFER_HLG
        const val SIDE = 64
    }
}
