package tech.idct.clipra.feature.editor

import android.content.Context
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
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.FrameRate
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import tech.idct.clipra.core.models.ModelStore
import java.io.File

/**
 * Previous frame and Next frame in the transport (#342): the playhead moves by one frame of the
 * project's frame rate, forward or back, and stays between 0 and the project's end.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EditorFrameStepTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var cache: MediaCache
    private lateinit var work: TestProxyWork

    private val sec = 1_000_000L

    private fun project(frameRate: FrameRate, durationUs: Long) = Project(
        id = "frames",
        name = "Steps",
        format = Format(frameRate = frameRate),
        media = listOf(
            MediaAsset("clip", "content://gone/clip", MediaKind.Video, durationUs = durationUs),
        ),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip("clip", ClipType.Video, 0, durationUs, MediaRef("clip", 0, durationUs)),
                ),
            ),
        ),
    )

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
    fun aStepMovesThePlayheadByOneFrameOfTheProjectsRate() {
        for ((frameRate, nextUs, backUs) in listOf(
            Triple(FrameRate.Fps25, 12_540_000L, 12_460_000L),
            Triple(FrameRate.Fps30, 12_533_334L, 12_466_666L),
        )) {
            val editor = editor(project(frameRate, 22 * sec))
            editor.awaitState { true }
            editor.seek(12_500_000)

            editor.stepFrame(true)
            assertEquals("$frameRate next", nextUs, editor.state.value.playheadUs)

            editor.stepFrame(false)
            editor.stepFrame(false)
            assertEquals("$frameRate back", backUs, editor.state.value.playheadUs)
        }
    }

    @Test
    fun previousFrameAtTheStartStaysAtTheStart() {
        val editor = editor(project(FrameRate.Fps30, 22 * sec))
        editor.awaitState { true }
        editor.seek(0)

        editor.stepFrame(false)

        assertEquals(0L, editor.state.value.playheadUs)
    }

    @Test
    fun nextFrameNearTheEndLandsOnTheEndAndStaysThere() {
        val editor = editor(project(FrameRate.Fps30, 22 * sec))
        editor.awaitState { true }
        editor.seek(22 * sec - 10_000)

        editor.stepFrame(true)
        assertEquals(22 * sec, editor.state.value.playheadUs)

        editor.stepFrame(true)
        assertEquals(22 * sec, editor.state.value.playheadUs)
    }

    private fun editor(project: Project): EditorViewModel {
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
