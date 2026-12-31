package tech.idct.clipra.feature.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Looper
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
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
import tech.idct.clipra.core.designsystem.ClipraTheme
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
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import tech.idct.clipra.core.models.ModelStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * A project made from another app's share (#338) takes the shared items in as the editor opens,
 * in the order they were shared. An item that can't be read, or a link a share may not bring, is
 * left out and the editor says so. No sender measured offered lasting access, so the items are
 * copied, and the project still has them once the grant has ended. A copy no project links any
 * more is deleted once the editor, the last open project, closes (#361).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EditorShareTest {
    @get:Rule
    val folder = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The editor's work that outlives it, apart from the autosaver, so a test can wait for it. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var cache: MediaCache
    private lateinit var work: TestProxyWork
    private lateinit var sender: PhotoPickerProvider

    /** The editor's project files and open projects, as [editor] made them. */
    private lateinit var files: ProjectFiles
    private lateinit var projects: OpenProjects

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

    /** A video that says no length would never play, so it is left out too (#545). */
    @Test
    fun aSharedVideoWithoutALengthIsLeftOutAndTheEditorSaysSo() {
        val editor = editor()

        editor.importShared(listOf(video("b"), video("live", durationMs = "0"), video("a")))

        val state = editor.awaitState { !it.importing && it.project!!.mainClips().size >= 2 }
        assertEquals(listOf("b.mp4", "a.mp4"), state.project!!.mainClips())
        assertEquals(2, state.project!!.media.size)
        assertEquals(EditorMessage.ImportFailed, state.message)
    }

    @Test
    fun addingMediaWithoutALengthChangesNothingAndSaysSo() {
        val editor = editor()
        val before = editor.awaitState { true }.project

        editor.import(withoutALength().map(Uri::parse))

        val state = editor.awaitState { !it.importing }
        assertEquals(EditorMessage.ImportFailed, state.message)
        assertEquals(before, state.project)
    }

    @Test
    fun replacingByMediaWithoutALengthKeepsTheClipAndSaysSo() {
        val editor = editor()
        editor.import(listOf(Uri.parse(video("a"))))
        val before = editor.awaitState { !it.importing && it.project!!.mainClips().size == 1 }
            .project!!
        editor.select(before.layers.first().clips.single().id)

        for (link in withoutALength()) {
            editor.dismissMessage()
            editor.replace(Uri.parse(link))

            val state = editor.awaitState { it.message != null || it.project != before }
            assertEquals(link, EditorMessage.ImportFailed, state.message)
            assertEquals(link, before, state.project)
        }
    }

    /** A photo Android can't decode would show nothing, so it is left out too (#544). */
    @Test
    fun aSharedPhotoWithoutADecoderIsLeftOutAndTheEditorSaysSo() {
        val editor = editor()

        editor.importShared(listOf(photo("b"), undecodablePhoto("scan"), photo("a")))

        val state = editor.awaitState { !it.importing && it.project!!.mainClips().size >= 2 }
        assertEquals(listOf("b.png", "a.png"), state.project!!.mainClips())
        assertEquals(2, state.project!!.media.size)
        assertEquals(2, copies().size)
        assertEquals(EditorMessage.ImportFailed, state.message)
    }

    @Test
    fun addingAPhotoWithoutADecoderChangesNothingAndSaysSo() {
        val editor = editor()
        val before = editor.awaitState { true }.project

        editor.import(listOf(Uri.parse(undecodablePhoto("scan"))))

        val state = editor.awaitState { !it.importing }
        assertEquals(EditorMessage.ImportFailed, state.message)
        assertEquals(before, state.project)
    }

    @Test
    fun replacingByAPhotoWithoutADecoderKeepsTheClipAndSaysSo() {
        val editor = editor()
        editor.import(listOf(Uri.parse(photo("a"))))
        val before = editor.awaitState { !it.importing && it.project!!.mainClips().size == 1 }
            .project!!
        editor.select(before.layers.first().clips.single().id)

        editor.replace(Uri.parse(undecodablePhoto("scan")))

        val state = editor.awaitState { it.message != null || it.project != before }
        assertEquals(EditorMessage.ImportFailed, state.message)
        assertEquals(before, state.project)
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

    /**
     * Undo of a share's import (#361): once the editor has closed, and with it the last open
     * project, the copy no project links any more is gone.
     */
    @Test
    fun anUndoneShareLeavesNoCopyOnceTheEditorCloses() {
        val editor = editor()
        editor.importShared(listOf(video("a")))
        editor.awaitState { !it.importing && it.project!!.mainClips().size == 1 }
        assertEquals(1, copies().size)

        editor.undo()
        editor.leave()

        assertEquals(emptyList<File>(), copies())
    }

    /** A share the project keeps keeps its copy once the editor has closed, linked by it. */
    @Test
    fun aKeptShareKeepsItsCopyOnceTheEditorCloses() {
        val editor = editor()
        editor.importShared(listOf(video("a")))
        editor.awaitState { !it.importing && it.project!!.mainClips().size == 1 }

        editor.leave()

        val copy = copies().single()
        val link = files.read(project.id)!!.media.single().uri
        assertEquals(copy.canonicalFile, SharedCopies(copy.parentFile!!).copyAt(link))
    }

    /**
     * While the editor is open its Redo can bring the copy back, so another project closing
     * meanwhile leaves the copy alone, even once the Undo is saved.
     */
    @Test
    fun anOpenEditorsUndoneShareKeepsItsCopyWhenAnotherProjectCloses() {
        val editor = editor()
        editor.importShared(listOf(video("a")))
        editor.awaitState { !it.importing && it.project!!.mainClips().size == 1 }
        editor.undo()
        // The autosave has written the Undo: the saved project links nothing.
        awaitSaved { it.media.isEmpty() }

        files.write(Project(id = "other", name = "Other"))
        runBlocking {
            projects.acquire("other")
            projects.release("other")
        }

        editor.redo()
        val state = editor.awaitState { it.project!!.media.isNotEmpty() }
        assertTrue(File(URI(state.project!!.media.single().uri)).exists())
    }

    /**
     * The editor's route takes the share in once (#338): coming back to it from another screen,
     * where its composition was left, imports nothing again.
     */
    @Test
    @Config(qualifiers = "w390dp-h844dp-xhdpi")
    fun comingBackToTheEditorDoesNotTakeTheShareAgain() {
        val editor = editor()
        val links = listOf(video("a"))
        val actions = EditorActions(onClose = {}, onExport = { _, _ -> }, onTool = { _, _ -> })
        lateinit var navigation: NavHostController
        compose.setContent {
            navigation = rememberNavController()
            ClipraTheme {
                NavHost(navigation, EditorRoute(projectId = project.id, shared = links)) {
                    composable<EditorRoute> { entry ->
                        val route = entry.toRoute<EditorRoute>()
                        EditorRoute(actions, shared = route.shared, viewModel = editor)
                    }
                    composable<Elsewhere> { Text("Elsewhere") }
                }
            }
        }
        editor.awaitRoute { !it.importing && it.project!!.mainClips().size == 1 }

        compose.runOnIdle { navigation.navigate(Elsewhere) }
        compose.onNodeWithText("Elsewhere").assertExists()
        compose.runOnIdle { navigation.popBackStack() }
        compose.onNodeWithTag("screen:Editor").assertExists()

        val state = editor.awaitRoute { !it.importing }
        assertEquals(listOf("a.mp4"), state.project!!.mainClips())
    }

    /** Another screen the editor's route can be left for. */
    @Serializable
    data object Elsewhere

    /** [awaitState] while the editor's route is composed: its frames go on meanwhile. */
    private fun EditorViewModel.awaitRoute(done: (EditorUiState) -> Boolean): EditorUiState {
        compose.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            state.value.loaded && done(state.value)
        }
        return state.value
    }

    /** The files in the copies' folder. */
    private fun copies(): List<File> = File(folder.root, SharedCopies.FOLDER).listFiles().orEmpty()
        .toList()

    /** Leaves the editor, as going back from it does, and waits for its project to close. */
    private fun EditorViewModel.leave() {
        val editor = this
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = editor as T
        }
        ViewModelProvider(store, factory)[EditorViewModel::class.java]
        store.clear()
        background.awaitIdle()
    }

    /** Waits until the saved project is [done]. */
    private fun awaitSaved(done: (Project) -> Boolean) {
        repeat(500) {
            if (files.read(project.id)?.let(done) == true) return
            Thread.sleep(10)
        }
        error("The project was never saved so: ${files.read(project.id)}")
    }

    private fun Project.mainClips(): List<String> = layers.first().clips.map { clip ->
        media.single { it.id == clip.source?.mediaId }.displayName
    }

    /**
     * A video the sending app shares as `content://<sender>/<id>`, named `<id>.mp4`, 4 s long
     * unless [durationMs] says otherwise; null when the file gives no length.
     */
    private fun video(id: String, durationMs: String? = "4000"): String {
        val uri = item(id, "mp4", "video/mp4")
        describeVideo(uri, durationMs)
        return uri.toString()
    }

    /** A sound shared as [video] is, named `<id>.mp3`. */
    private fun sound(id: String, durationMs: String?): String {
        val uri = item(id, "mp3", "audio/mpeg")
        durationMs?.let { describeDuration(uri, it) }
        return uri.toString()
    }

    /** A video and a sound, each with the length "0" and with none. */
    private fun withoutALength(): List<String> = listOf(
        video("video-0", durationMs = "0"),
        video("video-none", durationMs = null),
        sound("sound-0", durationMs = "0"),
        sound("sound-none", durationMs = null),
    )

    /** A photo shared as [video] is, named `<id>.png`, of a colour of its own. */
    private fun photo(id: String): String {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(id.hashCode() or Color.BLACK)
        val png = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)
        return item(id, "png", "image/png", png.toByteArray()).toString()
    }

    /** A photo named `<id>.tif` whose bytes no decoder knows. */
    private fun undecodablePhoto(id: String): String = item(id, "tif", "image/tiff").toString()

    private fun item(
        id: String,
        extension: String,
        mime: String,
        content: ByteArray = bytes(id),
    ): Uri {
        val file = File(folder.newFolder("sender-$id"), "$id.$extension")
            .apply { writeBytes(content) }
        sender.items[id] = PhotoPickerProvider.Item(file, mime, takenAtMillis = 0)
        return Uri.parse("content://$SENDER/$id")
    }

    private fun describeVideo(uri: Uri, durationMs: String? = "4000") {
        ShadowMediaMetadataRetriever.addMetadata(
            DataSource.toDataSource(context, uri),
            MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO,
            "yes",
        )
        durationMs?.let { describeDuration(uri, it) }
    }

    private fun describeDuration(uri: Uri, durationMs: String) {
        ShadowMediaMetadataRetriever.addMetadata(
            DataSource.toDataSource(context, uri),
            MediaMetadataRetriever.METADATA_KEY_DURATION,
            durationMs,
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
        this.files = files
        val copies = SharedCopies(File(folder.root, "shared"))
        val recordings = Recordings(File(folder.root, Recordings.FOLDER))
        val repository =
            ProjectRepository(files, NoIndex, { 0L }, io, copies, recordings)
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder("models")))
        val proxies = Proxies(context, cache)
        projects = OpenProjects(repository, scope)
        return EditorViewModel(
            context = context,
            projects = projects,
            importer = MediaImporter(context, cache, proxies, copies, access),
            mediaCache = cache,
            proxies = proxies,
            voices = voices,
            analyzer = SoundAnalyzer(cache, voices),
            recorder = VoiceRecorder(context, recordings),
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
