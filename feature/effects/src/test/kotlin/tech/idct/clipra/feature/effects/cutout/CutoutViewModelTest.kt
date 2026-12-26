package tech.idct.clipra.feature.effects.cutout

import android.content.Context
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
import tech.idct.clipra.core.engine.media.CutoutWorker
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.model.ChromaKey
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Cutout
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * The search for people on the Cutout board (#240): opening the board starts it, switching to
 * Chroma key stops it unless another clip of the same media cuts its people out, and switching
 * back to Remove background starts it again. A search that failed (#500) is said so, and Try
 * again or opening the board once more starts another.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class CutoutViewModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val boards = mutableListOf<CutoutViewModel>()
    private lateinit var cache: MediaCache

    /**
     * What the searches wait on. Held here: WorkManager holds a waiting worker only weakly,
     * and a GC would end it (#389).
     */
    private val never = CompletableDeferred<ListenableWorker.Result>()

    /** The searches made so far: WorkManager forgets a finished one as the next is queued. */
    private val searched = AtomicInteger()

    /** The worker of the [n]th search, from 1; by default it waits, as on a long clip. */
    private var searchWorker: (Context, WorkerParameters, n: Int) -> ListenableWorker =
        { context, params, _ -> worker(context, params) { never.await() } }
    private lateinit var cutouts: Cutouts

    /** The issue's 12 s green-screen take. */
    private val studio = MediaAsset(
        id = "studio",
        uri = "content://media/studio",
        kind = MediaKind.Video,
        displayName = "studio.mp4",
        durationUs = 12_000_000,
        width = 1920,
        height = 1080,
    )

    @Before
    fun setUp() {
        // Robolectric has no segmenter: the search runs until it is cancelled, as a long clip's
        // does on a phone.
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker =
                searchWorker(appContext, workerParameters, searched.incrementAndGet())
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(factory)
                .build(),
        )
        cache = MediaCache(folder.newFolder("cache"))
        cutouts = Cutouts(context, cache)
    }

    @After
    fun tearDown() {
        boards.forEach { it.viewModelScope.cancel() }
        WorkManager.getInstance(context).cancelAllWork().result.get()
        scope.cancel()
    }

    private fun take(id: String, startUs: Long = 0, cutout: Cutout? = null) = Clip(
        id = id,
        type = ClipType.Video,
        startUs = startUs,
        durationUs = 12_000_000,
        source = MediaRef(studio.id, 0, 12_000_000),
        cutout = cutout,
    )

    @Test
    fun chromaKeyStopsTheSearchAndRemoveBackgroundStartsItAgain() {
        val board = open(take("take"))
        board.awaitState { it.clip?.cutout == Cutout() }
        assertEquals(1, searching())

        board.setChroma(true)
        board.awaitState { it.cutout.key != null }
        assertEquals(0, searching())
        assertTrue(searches().any { it.state == WorkInfo.State.CANCELLED })

        board.setChroma(false)
        board.awaitState { it.cutout.key == null }
        assertEquals(1, searching())
    }

    @Test
    fun theSearchGoesOnWhileAnotherClipOfTheMediaCutsOutItsPeople() {
        val board = open(take("take"), take("take-2", startUs = 12_000_000, cutout = Cutout()))
        board.awaitState { it.clip?.cutout == Cutout() }

        board.setChroma(true)
        board.awaitState { it.cutout.key != null }

        assertEquals(1, searching())
    }

    @Test
    fun anotherClipOfTheMediaKeyedNeedsNoSearch() {
        val keyed = Cutout(key = ChromaKey())
        val board = open(take("take"), take("take-2", startUs = 12_000_000, cutout = keyed))
        board.awaitState { it.clip?.cutout == Cutout() }

        board.setChroma(true)
        board.awaitState { it.cutout.key != null }

        assertEquals(0, searching())
    }

    @Test
    fun aFailedSearchIsSaidSoAndTryAgainStartsAnother() {
        // Robolectric has no LiteRT, so the first search fails. Its work is still ending when
        // Try again asks, as it is for a moment on a phone.
        searchWorker = { context, params, n ->
            worker(context, params) {
                if (n == 1) runCatching { cutouts.prepare(studio) }
                never.await()
            }
        }
        val board = open(take("take"))
        board.awaitState { it.search == PersonSearch.Failed }

        board.retry()

        board.awaitState { it.search == PersonSearch.Finding(0f) }
        assertEquals(2, searched.get())
        assertEquals(1, searching())
    }

    @Test
    fun aSearchThatWaitsForItsTurnHasNotFailed() {
        val board = open(take("take"))
        board.awaitState { it.clip?.cutout == Cutout() }

        assertEquals(1, searching())
        assertEquals(PersonSearch.Finding(0f), board.state.value.search)
    }

    @Test
    fun openingTheBoardAgainSearchesAFailedMediaAgain() {
        failTheFirstSearch()
        open(take("take")).awaitState { it.search == PersonSearch.Failed }

        val again = open(take("take", cutout = Cutout()))

        again.awaitSecondSearch()
    }

    @Test
    fun goingBackFromChromaKeySearchesAFailedMediaAgain() {
        failTheFirstSearch()
        val board = open(take("take"))
        board.awaitState { it.search == PersonSearch.Failed }
        board.setChroma(true)
        board.awaitState { it.cutout.key != null }

        board.setChroma(false)

        board.awaitSecondSearch()
    }

    @Test
    fun askingDuringASearchStartsNoOther() {
        val board = open(take("take"))
        board.awaitState { it.clip?.cutout == Cutout() }
        val running = searches().single().id

        cutouts.request(studio)

        assertEquals(1, searching())
        assertEquals(running, searches().single().id)
        assertEquals(1, searched.get())
    }

    private fun worker(
        context: Context,
        params: WorkerParameters,
        work: suspend () -> ListenableWorker.Result,
    ): ListenableWorker = object : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = work()
    }

    /** The first search is the real one, which fails here and ends; a later one waits. */
    private fun failTheFirstSearch() {
        searchWorker = { context, params, n ->
            if (n == 1) {
                CutoutWorker(context, params, cutouts)
            } else {
                worker(context, params) { never.await() }
            }
        }
    }

    /**
     * Waits until the board is searching a second time. The state alone is not enough: it says
     * so once the media is no longer failed, and while the first work is still ending, the
     * second worker is made a moment later.
     */
    private fun CutoutViewModel.awaitSecondSearch() =
        awaitState { it.search == PersonSearch.Finding(0f) && searched.get() == 2 }

    /** The Cutout board on the first of [clips], in a project with the green-screen take. */
    private fun open(vararg clips: Clip): CutoutViewModel {
        val project = Project(
            id = "green",
            name = "Green screen",
            media = listOf(studio),
            layers = listOf(Layer("L1", clips = clips.toList())),
        )
        val files = ProjectFiles(folder.newFolder()).apply { write(project) }
        val copies = SharedCopies(File(folder.root, "shared"))
        val recordings = Recordings(File(folder.root, Recordings.FOLDER))
        val repository =
            ProjectRepository(files, NoIndex, { 0L }, Dispatchers.IO, copies, recordings)
        return CutoutViewModel(
            context = context,
            projects = OpenProjects(repository, scope),
            cutouts = cutouts,
            mediaCache = cache,
            appScope = scope,
            savedState = SavedStateHandle(mapOf("projectId" to "green", "clipId" to clips[0].id)),
        ).also { boards += it }
    }

    /** Every search for the take's people queued so far, finished or not. */
    private fun searches(): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(CutoutWorker.name(studio.id))
            .get()

    /** How many searches for the take's people are queued or running. */
    private fun searching(): Int {
        // A GC before every count: a search that only a GC could end would end here (#389).
        repeat(5) {
            System.gc()
            System.runFinalization()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return searches().count { !it.state.isFinished }
    }

    /** Runs the main looper until [done], while the board's work off the main thread ends. */
    private fun CutoutViewModel.awaitState(done: (CutoutUiState) -> Boolean): CutoutUiState {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.value.loaded && done(state.value)) return state.value
            Thread.sleep(10)
        }
        error("The board never got there: ${state.value}")
    }

    /** Home's index, which the board doesn't read. */
    private object NoIndex : ProjectIndexDao {
        override fun observeAll(): Flow<List<ProjectIndexEntry>> = flowOf(emptyList())

        override suspend fun get(id: String): ProjectIndexEntry? = null

        override suspend fun upsert(entry: ProjectIndexEntry) = Unit

        override suspend fun delete(id: String) = Unit
    }
}
