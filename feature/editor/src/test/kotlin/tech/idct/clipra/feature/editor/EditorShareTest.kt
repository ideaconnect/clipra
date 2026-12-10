package tech.idct.clipra.feature.editor

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import tech.idct.clipra.core.data.db.ProjectIndexDao
import tech.idct.clipra.core.data.db.ProjectIndexEntry
import tech.idct.clipra.core.data.project.OpenProjects
import tech.idct.clipra.core.data.project.ProjectFiles
import tech.idct.clipra.core.data.project.ProjectRepository
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.DecodedSounds
import tech.idct.clipra.core.engine.media.LastingAccess
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.MediaImporter
import tech.idct.clipra.core.engine.media.Proxies
import tech.idct.clipra.core.engine.media.ReversedSounds
import tech.idct.clipra.core.engine.media.ReversedVideos
import tech.idct.clipra.core.engine.media.SoundAnalyzer
import tech.idct.clipra.core.engine.media.Stabilizer
import tech.idct.clipra.core.engine.media.VoiceCleaner
import tech.idct.clipra.core.engine.media.VoiceRecorder
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.SharedCopies
import tech.idct.clipra.core.models.ModelStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * A project made from another app's share (#338) takes the shared items in as the editor opens,
 * in the order they were shared. An item that can't be read, or a link a share may not bring, is
 * left out and the editor says so. No sender measured offered lasting access, so the items are
 * copied, and the project still has them once the grant has ended.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EditorShareTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The editor's work that outlives it, apart from the autosaver, so a test can wait for it. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var cache: MediaCache
    private lateinit var work: TestProxyWork
    private lateinit var sender: PhotoPickerProvider

    /** A project as New project makes it: one empty layer. */
    private val project = Project(id = "shared", name = "Shared")

    @Before
    fun setUp() {
        work = TestProxyWork(context)
        cache = MediaCache(folder.newFolder("cache"))
        sender = Robolectric.setupContentProvider(PhotoPickerProvider::class.java, SENDER)
    }

    @After
    fun tearDown() {
        work.close(background)
        scope.cancel()
        background.cancel()
    }

    @Test
    fun sharedItemsGoOnTheMainLayerInTheOrderShared() {
        val editor = editor()

        editor.importShared(listOf(video("b"), video("c"), video("a")))

        val state = editor.awaitState { !it.importing && it.project!!.mainClips().size == 3 }
        assertEquals(listOf("b.mp4", "c.mp4", "a.mp4"), state.project!!.mainClips())
        assertEquals(null, state.message)
    }

    /**
     * The editor imports a share as it opens, often before its project has loaded: the items
     * wait for the project rather than being placed into nothing.
     */
    @Test
    fun aShareWaitsForTheProjectToLoad() {
        val gate = CountDownLatch(1)
        val io = Executors.newSingleThreadExecutor()
        // The project can't load until the gate opens.
        io.execute { gate.await() }
        val editor = editor(io = io.asCoroutineDispatcher())
        try {
            editor.importShared(listOf(video("b"), video("a")))
            // Long enough for the first copy, were it made before the project loaded.
            val copies = File(folder.root, "shared")
            var waited = 0
            while (copies.list().orEmpty().isEmpty() && waited++ < 200) Thread.sleep(10)
            Thread.sleep(200)
            gate.countDown()

            val state = editor.awaitState { !it.importing && it.project!!.mainClips().size == 2 }
            assertEquals(listOf("b.mp4", "a.mp4"), state.project!!.mainClips())
        } finally {
            gate.countDown()
            io.shutdown()
        }
    }

    @Test
    fun anItemThatCannotBeReadIsLeftOutAndTheEditorSaysSo() {
        val editor = editor()

        editor.importShared(listOf(video("b"), "content://$SENDER/gone", video("a")))

        val state = editor.awaitState { !it.importing && it.project!!.mainClips().size == 2 }
        assertEquals(listOf("b.mp4", "a.mp4"), state.project!!.mainClips())
        assertEquals(EditorMessage.ImportFailed, state.message)
    }

    @Test
    fun aShareWithNothingReadableLeavesTheEmptyProjectAndSaysSo() {
        val editor = editor()
        editor.awaitState { true }

        editor.importShared(listOf("content://$SENDER/gone"))

        val state = editor.awaitState { !it.importing && it.message != null }
        assertEquals(EditorMessage.ImportFailed, state.message)
        assertTrue(state.project!!.layers.all { it.clips.isEmpty() })
        assertTrue(state.project!!.media.isEmpty())
    }

    /**
     * A file link, even to a video the editor could read, and a link to Clipra's own provider are
     * not taken from a share: they are left out as unreadable.
     */
    @Test
    fun aShareMayNotBringFileLinksOrClipraOwnLinks() {
        val file = File(folder.newFolder("files"), "inside.mp4").apply { writeBytes(bytes("x")) }
        val fileLink = Uri.fromFile(file).also(::describeVideo).toString()
        val editor = editor()

        editor.importShared(
            listOf(fileLink, "content://${context.packageName}.files/1", video("a")),
        )

        val state = editor.awaitState { !it.importing && it.project!!.mainClips().size == 1 }
        assertEquals(listOf("a.mp4"), state.project!!.mainClips())
        assertEquals(EditorMessage.ImportFailed, state.message)
    }

    /**
     * Once the share's grant has ended, the copied item still plays: it is not missing. An item
     * kept by its own link, which only lasting access would keep readable, is missing then.
     */
    @Test
    fun aCopiedItemIsStillThereOnceTheGrantHasEnded() {
        // Only "kept" comes with lasting access.
        val editor = editor(LastingAccess { it.lastPathSegment == "kept" })
        editor.importShared(listOf(video("copied"), video("kept")))
        val imported = editor.awaitState { !it.importing && it.project!!.mainClips().size == 2 }
        val media = imported.project!!.media.associateBy { it.displayName }
        val copied = media.getValue("copied.mp4")
        val kept = media.getValue("kept.mp4")
        assertTrue(copied.uri.startsWith("file:"))
        assertEquals("content://$SENDER/kept", kept.uri)

        // The grant ends: the sending app's links can't be read any more.
        sender.items.clear()
        editor.recheckMedia()

        val state = editor.awaitState { kept.id in it.missingMedia }
        assertFalse(copied.id in state.missingMedia)
    }

    private fun Project.mainClips(): List<String> = layers.first().clips.map { clip ->
        media.single { it.id == clip.source?.mediaId }.displayName
    }

    /** A 4 s video the sending app shares as `content://<sender>/<id>`, named `<id>.mp4`. */
    private fun video(id: String): String {
        val file = File(folder.newFolder("sender-$id"), "$id.mp4").apply { writeBytes(bytes(id)) }
        sender.items[id] = PhotoPickerProvider.Item(file, "video/mp4", takenAtMillis = 0)
        val uri = Uri.parse("content://$SENDER/$id")
        describeVideo(uri)
        return uri.toString()
    }

    private fun describeVideo(uri: Uri) {
        val source = DataSource.toDataSource(context, uri)
        ShadowMediaMetadataRetriever.addMetadata(
            source,
            MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO,
            "yes",
        )
        ShadowMediaMetadataRetriever.addMetadata(
            source,
            MediaMetadataRetriever.METADATA_KEY_DURATION,
            "4000",
        )
    }

    /** Bytes of their own for each [name], so each video has its own fingerprint. */
    private fun bytes(name: String) = ByteArray(4_096) { (it * 31 + name.hashCode()).toByte() }

    /** The editor on [project], with the sending apps' links refused lasting access, as measured. */
    private fun editor(
        access: LastingAccess = LastingAccess { false },
        io: CoroutineDispatcher = Dispatchers.IO,
    ): EditorViewModel {
        val files = ProjectFiles(folder.newFolder("projects"))
        files.write(project)
        val copies = SharedCopies(File(folder.root, "shared"))
        val repository = ProjectRepository(files, NoIndex, { 0L }, io, copies)
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder("models")))
        val proxies = Proxies(context, cache)
        return EditorViewModel(
            context = context,
            projects = OpenProjects(repository, scope),
            importer = MediaImporter(context, cache, proxies, copies, access),
            mediaCache = cache,
            proxies = proxies,
            voices = voices,
            analyzer = SoundAnalyzer(cache, voices),
            recorder = VoiceRecorder(context),
            cutouts = Cutouts(context, cache),
            stabilizer = Stabilizer(context, cache),
            reversedSounds = ReversedSounds(context, cache),
            reversedVideos = ReversedVideos(context, cache),
            decodedSounds = DecodedSounds(context, cache),
            appScope = background,
            savedState = SavedStateHandle(mapOf("projectId" to project.id)),
        )
    }

    /** Runs the main looper until [done], while the editor's work off the main thread ends. */
    private fun EditorViewModel.awaitState(done: (EditorUiState) -> Boolean): EditorUiState {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.value.loaded && done(state.value)) return state.value
            Thread.sleep(10)
        }
        error("The editor never got there: ${state.value}")
    }

    /** Home's index, which the editor doesn't read. */
    private object NoIndex : ProjectIndexDao {
        override fun observeAll(): Flow<List<ProjectIndexEntry>> = flowOf(emptyList())

        override suspend fun get(id: String): ProjectIndexEntry? = null

        override suspend fun upsert(entry: ProjectIndexEntry) = Unit

        override suspend fun delete(id: String) = Unit
    }

    private companion object {
        const val SENDER = "com.example.sharing"
    }
}
