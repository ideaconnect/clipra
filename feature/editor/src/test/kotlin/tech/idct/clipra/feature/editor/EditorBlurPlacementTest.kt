package tech.idct.clipra.feature.editor

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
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
import tech.idct.clipra.core.model.Background
import tech.idct.clipra.core.model.Fit
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import tech.idct.clipra.core.models.ModelStore
import java.io.File

/**
 * Videos and photos put on the timeline of a Blur project show whole (Fit), so the blurred fill
 * shows around them (#334); on a colour they cover the frame (Fill), as before. Both ways in:
 * an import (the picker) and the tablet's media bin.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EditorBlurPlacementTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The editor's work that outlives it, apart from the autosaver, so a test can wait for it. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var cache: MediaCache
    private lateinit var work: TestProxyWork

    @Before
    fun setUp() {
        work = TestProxyWork(context)
        cache = MediaCache(folder.newFolder("cache"))
    }

    @After
    fun tearDown() {
        work.close(background)
        scope.cancel()
        background.cancel()
    }

    @Test
    fun anImportIntoABlurProjectIsPlacedWhole() {
        assertEquals(Fit.Fit, imported(Background.Blur))
    }

    @Test
    fun anImportIntoABlackProjectCoversTheFrame() {
        assertEquals(Fit.Fill, imported(Background.Black))
    }

    @Test
    fun theMediaBinPlacesWholeOnBlurAndCoveringOnAColour() {
        assertEquals(Fit.Fit, fromTheBin(Background.Blur, MediaKind.Video))
        assertEquals(Fit.Fit, fromTheBin(Background.Blur, MediaKind.Photo))
        assertEquals(Fit.Fill, fromTheBin(Background.Black, MediaKind.Video))
        assertEquals(Fit.Fill, fromTheBin(Background.Yellow, MediaKind.Photo))
    }

    /** How a video picked into a new project on [background] is placed. */
    private fun imported(background: Background): Fit {
        val project = Project(id = "p", name = "Lisbon", format = Format(background = background))
        val editor = editor(project)
        editor.awaitState { true }
        editor.import(listOf(video("tram")))
        val state = editor.awaitState { s ->
            !s.importing && s.project!!.layers.sumOf { it.clips.size } == 1
        }
        return state.project!!.layers.flatMap { it.clips }.single().transform.value.fit
    }

    /** How the project's own [kind] of media, put on the timeline from the bin, is placed. */
    private fun fromTheBin(background: Background, kind: MediaKind): Fit {
        val file = File(folder.newFolder(), "media").apply { writeBytes(ByteArray(16)) }
        val asset = MediaAsset("m", Uri.fromFile(file).toString(), kind, durationUs = 4_000_000)
        val project = Project(
            id = "p",
            name = "Lisbon",
            format = Format(background = background),
            media = listOf(asset),
        )
        val editor = editor(project)
        editor.awaitState { true }
        editor.addToTimeline(asset.id)
        val state = editor.awaitState { s -> s.project!!.layers.sumOf { it.clips.size } == 1 }
        return state.project!!.layers.flatMap { it.clips }.single().transform.value.fit
    }

    /** A 4 s video named [name] with sound, as a picked file. */
    private fun video(name: String): Uri {
        val file = File(folder.newFolder(name), "$name.mp4")
            .apply { writeBytes(ByteArray(4_096) { (it * name.length).toByte() }) }
        val uri = Uri.fromFile(file)
        val source = DataSource.toDataSource(context, uri)
        for (key in listOf(
            MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO,
            MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO,
        )) {
            ShadowMediaMetadataRetriever.addMetadata(source, key, "yes")
        }
        ShadowMediaMetadataRetriever.addMetadata(
            source,
            MediaMetadataRetriever.METADATA_KEY_DURATION,
            "4000",
        )
        return uri
    }

    private fun editor(project: Project): EditorViewModel {
        // Each editor of a test has its own folders.
        val files = ProjectFiles(folder.newFolder())
        files.write(project)
        val copies = SharedCopies(File(folder.root, "shared"))
        val recordings = Recordings(File(folder.root, Recordings.FOLDER))
        val repository =
            ProjectRepository(files, NoIndex, { 0L }, Dispatchers.IO, copies, recordings)
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder()))
        val proxies = Proxies(context, cache)
        return EditorViewModel(
            context = context,
            projects = OpenProjects(repository, scope),
            importer = MediaImporter(context, cache, proxies, copies, LastingAccess.of(context)),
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
}
