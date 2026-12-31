package tech.idct.clipra.core.engine.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.SharedCopies
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlin.random.Random

/**
 * A photo Android can't decode is refused on import (#544), before a share is copied: its clip
 * would show nothing. One cut short that is still drawn as far as it goes is taken. Native
 * graphics decode with the real Skia; without them nothing is decoded.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoImportTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var sender: SharingAppProvider
    private lateinit var copies: SharedCopies
    private lateinit var cache: MediaCache

    @Before
    fun setUp() {
        sender = Robolectric.setupContentProvider(SharingAppProvider::class.java, SENDER)
        copies = SharedCopies(File(folder.root, "files/shared"))
        cache = MediaCache(folder.newFolder("cache"))
    }

    /** A TIFF, also under a JPEG's type, and a web page saved under a photo's name. */
    @Test
    fun aPhotoWithoutADecoderIsRefusedAndNotCopied() {
        val tiff = Base64.getDecoder().decode(TIFF)
        val page = "<!doctype html><title>Sign in</title>".toByteArray()

        assertRefused("scan.tif", "image/tiff", tiff)
        assertRefused("scan.jpg", "image/jpeg", tiff)
        assertRefused("page.jpg", "image/jpeg", page)
    }

    /**
     * The start of the file gives the photo's size, but the picture can't be decoded, as with a
     * HEIC that was only partly copied, which has no decoder here.
     */
    @Test
    fun aPhotoWithASizeButNoPictureIsRefusedAndNotCopied() {
        val png = photo(Bitmap.CompressFormat.PNG)
        val damaged = png.copyOf(png.size / 2).copyOf(png.size)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(damaged, 0, damaged.size, bounds)
        assertEquals(WIDTH to HEIGHT, bounds.outWidth to bounds.outHeight)
        assertNull(BitmapFactory.decodeByteArray(damaged, 0, damaged.size))

        assertRefused("damaged.png", "image/png", damaged)
    }

    @Test
    fun aPhotoCutShortThatIsStillDrawnIsImported() {
        val photos = listOf(
            Triple("cut.jpg", "image/jpeg", photo(Bitmap.CompressFormat.JPEG)),
            Triple("cut.png", "image/png", photo(Bitmap.CompressFormat.PNG)),
        )
        for ((name, mime, whole) in photos) {
            val cut = whole.copyOf(whole.size * 6 / 10)
            for (lasting in listOf(false, true)) {
                // A thumbnail made for the one before would answer for the next.
                cache.clear()

                val asset = runBlocking { importer(lasting).importShared(share(name, mime, cut)) }

                val case = "$name, lasting $lasting"
                assertEquals(case, MediaKind.Photo, asset.kind)
                assertEquals(case, WIDTH to HEIGHT, asset.width to asset.height)
                assertTrue(case, cache.thumbnail(asset.id).isFile)
            }
        }
    }

    /** [bytes] are refused with and without lasting access, and nothing is kept of them. */
    private fun assertRefused(name: String, mime: String, bytes: ByteArray) {
        for (lasting in listOf(false, true)) {
            val case = "$name as $mime, lasting $lasting"
            val uri = share(name, mime, bytes)

            assertThrows(case, IOException::class.java) {
                runBlocking { importer(lasting).importShared(uri) }
            }
            assertFalse(case, copies.folder.exists())
        }
    }

    private fun importer(lasting: Boolean) = MediaImporter(
        context,
        cache,
        Proxies(context, cache),
        copies,
        LastingAccess { lasting },
    )

    /** [bytes] shared by the sending app under [name], of the type [mime]. */
    private fun share(name: String, mime: String, bytes: ByteArray): Uri {
        val id = "${sender.items.size}"
        val file = File(folder.newFolder("sender-$id"), name).apply { writeBytes(bytes) }
        sender.items[id] = SharingAppProvider.Item(file, name, mime)
        return Uri.parse("content://$SENDER/$id")
    }

    /** A photo of noise, so its bytes are spread evenly over the picture. */
    private fun photo(format: Bitmap.CompressFormat): ByteArray {
        val random = Random(544)
        val pixels = IntArray(WIDTH * HEIGHT) { random.nextInt() or OPAQUE }
        val bitmap = Bitmap.createBitmap(pixels, WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().also { bitmap.compress(format, 90, it) }.toByteArray()
    }

    private companion object {
        const val SENDER = "com.example.sharing"
        const val WIDTH = 160
        const val HEIGHT = 120
        const val OPAQUE = 0xFF shl 24

        /** A whole TIFF of one grey pixel, uncompressed. */
        const val TIFF =
            "SUkqAAgAAAAJAAABAwABAAAAAQAAAAEBAwABAAAAAQAAAAIBAwABAAAACAAAAAMBAwABAAAA" +
                "AQAAAAYBAwABAAAAAQAAABEBBAABAAAAegAAABUBAwABAAAAAQAAABYBAwABAAAAAQAAABcB" +
                "BAABAAAAAQAAAAAAAACA"
    }
}
