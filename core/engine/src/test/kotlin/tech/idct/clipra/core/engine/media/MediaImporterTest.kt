package tech.idct.clipra.core.engine.media

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.SharedCopies
import java.io.File
import java.io.IOException
import java.util.Base64

/**
 * Media shared by other apps (#338). A share's grant ends with the activity that got it, and no
 * sender measured offered lasting access, so such an item is copied into Clipra's own storage
 * and linked there; an item with lasting access keeps its link. A share may only bring other
 * apps' `content:` links.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MediaImporterTest {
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

    @Test
    fun anItemWithoutLastingAccessIsCopiedAndLinkedThere() = runBlocking {
        val bytes = sound(seed = 1)
        val uri = share("1", "Morning birds.mp3", bytes)
        val fingerprint = MediaInspector.fingerprint(context, uri)

        val asset = importer(lasting = false).importShared(uri)

        val copy = File(copies.folder, "$fingerprint.mp3")
        assertEquals(Uri.fromFile(copy).toString(), asset.uri)
        assertArrayEquals(bytes, copy.readBytes())
        // Described as the shared item: its name, not the copy's, and its fingerprint.
        assertEquals(fingerprint, asset.id)
        assertEquals("Morning birds.mp3", asset.displayName)
        assertEquals(MediaKind.Audio, asset.kind)
        assertEquals(bytes.size.toLong(), asset.sizeBytes)
        assertEquals(emptyList<String>(), partialFiles())

        // Still there once the grant has ended: the link reads the copy.
        sender.items.clear()
        assertEquals(fingerprint, MediaInspector.fingerprint(context, Uri.parse(asset.uri)))
    }

    @Test
    fun theSameContentSharedTwiceIsKeptOnce() = runBlocking {
        val bytes = sound(seed = 2)
        val importer = importer(lasting = false)
        val first = importer.importShared(share("1", "birds.mp3", bytes))
        val copy = File(Uri.parse(first.uri).path!!).apply { setLastModified(0) }

        val second = importer.importShared(share("2", "birds again.mp3", bytes.copyOf()))

        assertEquals(first.id, second.id)
        assertEquals(first.uri, second.uri)
        assertEquals("birds again.mp3", second.displayName)
        assertEquals(listOf(copy.name), copies.folder.list()!!.toList())
        // Not written again.
        assertEquals(0L, copy.lastModified())
    }

    @Test
    fun aCopyOfAnItemThatChangesWhileCopiedLeavesNoFile() {
        val uri = share("1", "birds.mp3", sound(seed = 3))
        // Inspected first, then opened again for the copy, which reads other bytes.
        sender.changeAfterOpens = 1
        sender.changed = folder.newFile("changed.mp3").apply { writeBytes(sound(seed = 4)) }

        assertThrows(IOException::class.java) {
            runBlocking { importer(lasting = false).importShared(uri) }
        }

        assertEquals(emptyList<String>(), copies.folder.list().orEmpty().toList())
        assertEquals(emptyList<String>(), partialFiles())
    }

    /** As on a phone whose storage refuses the write: nothing is left behind. */
    @Test
    fun aCopyThatCannotBeWrittenLeavesNoFile() {
        val uri = share("1", "birds.mp3", sound(seed = 5))
        // A file where the folder would be, so the copy has nowhere to go.
        copies = SharedCopies(File(folder.root, "files/shared").apply { parentFile!!.mkdirs() })
        copies.folder.writeText("not a folder")

        assertThrows(IOException::class.java) {
            runBlocking { importer(lasting = false).importShared(uri) }
        }

        assertEquals("not a folder", copies.folder.readText())
        assertEquals(emptyList<String>(), partialFiles())
    }

    /** A partial copy that a killed app left goes with a later copy, once it is a day old. */
    @Test
    fun aStalePartialCopyIsRemovedByALaterCopy() = runBlocking {
        copies.folder.mkdirs()
        val stale = File(copies.folder, ".copy1.part").apply {
            writeText("cut short")
            setLastModified(System.currentTimeMillis() - 25 * 60 * 60 * 1000L)
        }
        val writing = File(copies.folder, ".copy2.part").apply { writeText("being written") }

        importer(lasting = false).importShared(share("1", "birds.mp3", sound(seed = 7)))

        assertFalse(stale.exists())
        assertTrue(writing.exists())
    }

    @Test
    fun anItemWithLastingAccessKeepsItsLink() = runBlocking {
        val uri = share("1", "birds.mp3", sound(seed = 6))

        val asset = importer(lasting = true).importShared(uri)

        assertEquals(uri.toString(), asset.uri)
        assertEquals("birds.mp3", asset.displayName)
        assertFalse(copies.folder.exists())
    }

    /**
     * A `file:` link or one of Clipra's own providers could point into Clipra's own storage:
     * refused unopened, as an item that can't be read.
     */
    @Test
    fun aShareMayOnlyBringOtherAppsContentLinks() {
        val document = File(context.filesDir, "projects/p/project.json").apply {
            parentFile!!.mkdirs()
            writeText("{}")
        }
        val own = "${context.packageName}.files"
        val clipra = Robolectric.setupContentProvider(SharingAppProvider::class.java, own)
        clipra.items["1"] = SharingAppProvider.Item(document, "project.json", "video/mp4")
        val refused = listOf(
            Uri.fromFile(document),
            // A file link with a host still reads the path on this phone.
            Uri.parse("file://localhost${document.absolutePath}"),
            Uri.parse("file://${copies.folder.absolutePath}/../projects/p/project.json"),
            Uri.parse("content://$own/1"),
            // A user before the authority names the same provider.
            Uri.parse("content://0@$own/1"),
            Uri.parse("content://${context.packageName}/1"),
            Uri.parse("https://example.com/birds.mp3"),
        )

        for (uri in refused) {
            assertThrows(uri.toString(), IllegalArgumentException::class.java) {
                runBlocking { importer(lasting = false).importShared(uri) }
            }
        }

        assertEquals(0, clipra.opens)
        assertFalse(copies.folder.exists())
        assertEquals("{}", document.readText())
    }

    /** A clip is as long as its media, so one of a file without a length never plays (#545). */
    @Test
    fun aVideoOrSoundWithoutALengthIsRefusedAndNotCopied() {
        var id = 0
        for (mime in listOf("video/webm", "audio/webm")) {
            for (durationMs in listOf("0", null)) {
                for (lasting in listOf(false, true)) {
                    val bytes = sound(seed = 8)
                    val uri = share("${++id}", "recorded.webm", bytes, mime, durationMs)

                    assertThrows("$mime, $durationMs, $lasting", IOException::class.java) {
                        runBlocking { importer(lasting).importShared(uri) }
                    }
                    assertFalse(copies.folder.exists())
                }
            }
        }
    }

    /** A sound may be very short, and a photo has no length of its own. */
    @Test
    fun aVeryShortSoundAndAnAnimatedPhotoAreImported() = runBlocking {
        val importer = importer(lasting = true)
        val gif = Base64.getDecoder().decode(
            "R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7",
        )

        val blip = importer.importShared(share("1", "blip.mp3", sound(seed = 9), durationMs = "20"))
        val photo = importer.importShared(share("2", "wave.gif", gif, "image/gif", null))

        assertEquals(20_000L, blip.durationUs)
        assertEquals(MediaKind.Photo, photo.kind)
    }

    /** A voiceover keeps its own rule for the shortest length (#41). */
    @Test
    fun aRecordingWithoutALengthIsImported() = runBlocking {
        val file = folder.newFile("voiceover.m4a").apply { writeBytes(sound(seed = 10)) }

        val asset = importer(lasting = true).importRecording(file, "Voiceover 1")

        assertEquals("Voiceover 1", asset.displayName)
        assertEquals(0L, asset.durationUs)
    }

    private fun importer(lasting: Boolean) = MediaImporter(
        context,
        cache,
        Proxies(context, cache),
        copies,
        LastingAccess { lasting },
    )

    /**
     * [bytes] shared by the sending app as `content://<sender>/<id>`, named [name], of the type
     * [mime]. The retriever says it plays [durationMs]; null when the file gives no length.
     */
    private fun share(
        id: String,
        name: String,
        bytes: ByteArray,
        mime: String = "audio/mpeg",
        durationMs: String? = "4000",
    ): Uri {
        val file = File(folder.newFolder("sender-$id"), name).apply { writeBytes(bytes) }
        sender.items[id] = SharingAppProvider.Item(file, name, mime)
        val uri = Uri.parse("content://$SENDER/$id")
        if (mime.startsWith("video/")) {
            describe(uri, MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO, "yes")
        }
        durationMs?.let { describe(uri, MediaMetadataRetriever.METADATA_KEY_DURATION, it) }
        return uri
    }

    private fun describe(uri: Uri, key: Int, value: String) = ShadowMediaMetadataRetriever
        .addMetadata(DataSource.toDataSource(context, uri), key, value)

    /** Three megabytes, so the fingerprint's two samples differ; each [seed] its own. */
    private fun sound(seed: Int) = ByteArray(3 shl 20) { (it * 31 + seed * 7 + it / 4096).toByte() }

    private fun partialFiles(): List<String> =
        copies.folder.list().orEmpty().filter { it.endsWith(".part") } +
            context.cacheDir.list().orEmpty().filter { it.endsWith(".part") }

    private companion object {
        const val SENDER = "com.example.sharing"
    }
}
