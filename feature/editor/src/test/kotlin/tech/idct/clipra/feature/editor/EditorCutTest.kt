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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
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
import tech.idct.clipra.core.model.CaptionSpec
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.LinkGroup
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import tech.idct.clipra.core.model.Word
import tech.idct.clipra.core.models.ModelStore
import java.io.File

/**
 * Cut left and Cut right from the quick actions (#293): the part of the selected clip before or
 * after the playhead goes, as one undo step. After Cut left the part that is left is selected and
 * the playhead is on its start, so the preview shows the same frame; after Cut right the clip
 * stays selected and the playhead stays.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EditorCutTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The editor's work that outlives it, apart from the autosaver, so a test can wait for it. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var cache: MediaCache
    private lateinit var work: TestProxyWork

    private val sec = 1_000_000L

    // L1: talk (10-20 s), then tram (20-22 s). L2: talk's captions, c1 (10-12 s), c2 (13-15 s).
    private val project = Project(
        id = "cuts",
        name = "Interview",
        media = listOf(
            MediaAsset("talk", "content://gone/talk", MediaKind.Video, durationUs = 30 * sec),
            MediaAsset("tram", "content://gone/tram", MediaKind.Video, durationUs = 3 * sec),
        ),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip("talk", ClipType.Video, 10 * sec, 10 * sec, MediaRef("talk", 0, 10 * sec)),
                    Clip("tram", ClipType.Video, 20 * sec, 2 * sec, MediaRef("tram", 0, 2 * sec)),
                ),
            ),
            Layer(
                "L2",
                clips = listOf(caption("c1", 10 * sec), caption("c2", 13 * sec)),
            ),
        ),
        links = listOf(LinkGroup("heard", listOf("talk", "c1", "c2"))),
    )

    private fun caption(id: String, startUs: Long) = Clip(
        id,
        ClipType.Caption,
        startUs,
        2 * sec,
        caption = CaptionSpec(listOf(Word(id, 0, sec))),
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
    fun cutLeftSelectsWhatIsLeftAndPutsThePlayheadOnItsStart() {
        val editor = editor()
        val opened = editor.awaitState { true }.project
        editor.select("talk")
        editor.seek(12_500_000)

        editor.cutLeft()

        val state = editor.awaitState { it.project!!.findClip("talk") == null }
        val edited = state.project!!
        val kept = edited.layers[0].clips.first()
        assertNotEquals("talk", kept.id)
        assertEquals(kept.id, state.selectedClipId)
        // Ripple is on: what is left starts where the clip did, on the same frame of the video.
        assertEquals(10 * sec, kept.startUs)
        assertEquals(10 * sec, state.playheadUs)
        assertEquals(MediaRef("talk", 2_500_000, 10 * sec), kept.source)
        assertNull(edited.findClip("c1"))
        assertEquals(10_500_000L, edited.findClip("c2")!!.second.startUs)
        assertNull(state.message)

        // One undo step brings the clip back.
        editor.undo()
        editor.awaitState { it.project == opened }
    }

    @Test
    fun cutLeftWithoutRippleLeavesThePlayheadOnTheSameFrame() {
        val editor = editor()
        editor.awaitState { true }
        editor.setRipple(false)
        editor.select("talk")
        editor.seek(12_500_000)

        editor.cutLeft()

        val state = editor.awaitState { it.project!!.findClip("talk") == null }
        val edited = state.project!!
        val kept = edited.layers[0].clips.first()
        assertEquals(kept.id, state.selectedClipId)
        assertEquals(12_500_000L, kept.startUs)
        assertEquals(12_500_000L, state.playheadUs)
        assertEquals(20 * sec, edited.findClip("tram")!!.second.startUs)
    }

    @Test
    fun cutRightKeepsTheClipSelectedAndThePlayheadWhereItIs() {
        val editor = editor()
        editor.awaitState { true }
        editor.select("talk")
        editor.seek(12_500_000)

        editor.cutRight()

        val state = editor.awaitState { it.project!!.findClip("c2") == null }
        val edited = state.project!!
        assertEquals("talk", state.selectedClipId)
        assertEquals(12_500_000L, state.playheadUs)
        assertEquals(12_500_000L, edited.findClip("talk")!!.second.endUs)
        assertEquals(12_500_000L, edited.findClip("tram")!!.second.startUs)
        assertEquals(listOf("talk", "tram"), edited.layers[0].clips.map { it.id })
    }

    /** Where Split can't cut, neither can they: nothing changes, and the editor says so. */
    @Test
    fun aCutTooCloseToAnEdgeChangesNothing() {
        val editor = editor()
        val opened = editor.awaitState { true }.project
        editor.select("talk")
        editor.seek(10 * sec + 1_000)

        editor.cutLeft()

        val state = editor.awaitState { it.message != null }
        assertEquals(EditorMessage.CantSplitHere, state.message)
        assertEquals(opened, state.project)
        assertEquals("talk", state.selectedClipId)
        assertEquals(10 * sec + 1_000, state.playheadUs)
    }

    private fun editor(): EditorViewModel {
        val files = ProjectFiles(folder.newFolder("projects"))
        files.write(project)
        val copies = SharedCopies(File(folder.root, "shared"))
        val recordings = Recordings(File(folder.root, Recordings.FOLDER))
        val repository =
            ProjectRepository(files, NoIndex, { 0L }, Dispatchers.IO, copies, recordings)
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder("models")))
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
