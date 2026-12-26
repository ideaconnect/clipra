package tech.idct.clipra.feature.editor

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.CoroutineWorker
import androidx.work.ListenableWorker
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
import kotlinx.coroutines.runBlocking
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
import tech.idct.clipra.core.engine.media.CutoutWorker
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.DecodedSounds
import tech.idct.clipra.core.engine.media.LastingAccess
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.MediaImporter
import tech.idct.clipra.core.engine.media.Proxies
import tech.idct.clipra.core.engine.media.ReversedSounds
import tech.idct.clipra.core.engine.media.ReversedVideos
import tech.idct.clipra.core.engine.media.SoundAnalyzer
import tech.idct.clipra.core.engine.media.StabilizeWorker
import tech.idct.clipra.core.engine.media.Stabilizer
import tech.idct.clipra.core.engine.media.VoiceCleaner
import tech.idct.clipra.core.engine.media.VoiceRecorder
import tech.idct.clipra.core.model.Animation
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
import tech.idct.clipra.core.model.Stabilization
import tech.idct.clipra.core.model.edit.RelinkMedia
import tech.idct.clipra.core.models.ModelStore
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * A search for people or a camera motion analysis that failed (#500) is not started again by an
 * edit, only when there is another file to read or when it is asked for.
 *
 * The project has one clip with a cutout and stabilization, of a video that can't be read. The
 * workers are the real ones: Robolectric has no LiteRT and reads no video, so both fail.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EditorFailedSearchTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What the other works wait on, such as the proxy's: they make nothing here. */
    private val never = CompletableDeferred<ListenableWorker.Result>()

    /** The searches for people and the analyses made so far. */
    private val searches = AtomicInteger()
    private val analyses = AtomicInteger()

    /** Run by the first search in place of the worker's own work, when a test sets it. */
    private var firstSearch: (suspend () -> ListenableWorker.Result)? = null
    private var firstAnalysis: (suspend () -> ListenableWorker.Result)? = null

    private lateinit var cache: MediaCache
    private lateinit var cutouts: Cutouts
    private lateinit var stabilizer: Stabilizer
    private lateinit var original: File
    private lateinit var asset: MediaAsset
    private lateinit var projects: OpenProjects

    @Before
    fun setUp() {
        cache = MediaCache(folder.newFolder("cache"))
        cutouts = Cutouts(context, cache)
        stabilizer = Stabilizer(context, cache)
        val factory = object : WorkerFactory() {
            override fun createWorker(
                appContext: Context,
                workerClassName: String,
                workerParameters: WorkerParameters,
            ): ListenableWorker = when (workerClassName) {
                CutoutWorker::class.java.name ->
                    firstSearch.takeIf { searches.incrementAndGet() == 1 }
                        ?.let { worker(appContext, workerParameters, it) }
                        ?: CutoutWorker(appContext, workerParameters, cutouts)

                StabilizeWorker::class.java.name ->
                    firstAnalysis.takeIf { analyses.incrementAndGet() == 1 }
                        ?.let { worker(appContext, workerParameters, it) }
                        ?: StabilizeWorker(appContext, workerParameters, stabilizer)

                else -> worker(appContext, workerParameters) { never.await() }
            }
        }
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerFactory(factory)
                .build(),
        )

        original = File(folder.root, "broken.mp4")
        asset = MediaAsset(
            id = MEDIA,
            uri = Uri.fromFile(original).toString(),
            kind = MediaKind.Video,
            displayName = "broken.mp4",
            durationUs = 2_000_000,
            width = 1920,
            height = 1080,
        )
        val clip = Clip(
            id = CLIP,
            type = ClipType.Video,
            startUs = 0,
            durationUs = 2_000_000,
            source = MediaRef(MEDIA, 0, 2_000_000),
            cutout = Cutout(),
            stabilize = Stabilization(),
        )
        val project = Project(
            id = "lisbon",
            name = "Lisbon weekend",
            media = listOf(asset),
            layers = listOf(Layer("L1", clips = listOf(clip))),
        )
        val files = ProjectFiles(folder.newFolder("projects")).apply { write(project) }
        val copies = SharedCopies(File(folder.root, "shared"))
        val recordings = Recordings(File(folder.root, Recordings.FOLDER))
        val repository =
            ProjectRepository(files, NoIndex, { 0L }, Dispatchers.IO, copies, recordings)
        projects = OpenProjects(repository, scope)
    }

    @After
    fun tearDown() {
        background.awaitIdle()
        WorkManager.getInstance(context).cancelAllWork().result.get()
        scope.cancel()
        background.cancel()
    }

    @Test
    fun anEditStartsNoFailedSearchOfAFileThatIsNoVideo() {
        original.writeBytes(ByteArray(64))
        anEditStartsNothing()
    }

    @Test
    fun anEditStartsNoFailedSearchOfAGoneFile() = anEditStartsNothing()

    private fun anEditStartsNothing() {
        val editor = editor()
        awaitBothFailed()

        editor.animate()
        settle()

        assertStarted(searches = 1, analyses = 1)
    }

    /** The same content picked elsewhere keeps the media's id. */
    @Test
    fun aRelinkStartsBothAgain() {
        val editor = editor()
        awaitBothFailed()
        val moved = File(folder.root, "moved.mp4").apply { writeBytes(ByteArray(64)) }

        val session = runBlocking { projects.acquire("lisbon")!! }
        session.edit(RelinkMedia(MEDIA, asset.copy(uri = Uri.fromFile(moved).toString())))
        settle()

        assertStarted(searches = 2, analyses = 2)
    }

    @Test
    fun theNextEditStartsBothOnceTheFileIsBack() {
        val editor = editor()
        awaitBothFailed()

        original.writeBytes(ByteArray(64))
        editor.animate()
        settle()

        assertStarted(searches = 2, analyses = 2)
    }

    @Test
    fun theNextEditStartsBothOnceThereIsAProxy() {
        original.writeBytes(ByteArray(64))
        val editor = editor()
        awaitBothFailed()

        makeProxy()
        editor.animate()
        settle()

        assertStarted(searches = 2, analyses = 2)
    }

    /** The search read the original, so the proxy made meanwhile is another file to read. */
    @Test
    fun aProxyMadeDuringTheSearchCountsAsAnotherFile() {
        original.writeBytes(ByteArray(64))
        firstSearch = {
            // The stop check is asked after the search has failed, and here the proxy lands.
            runCatching {
                cutouts.prepare(asset) {
                    makeProxy()
                    false
                }
            }
            ListenableWorker.Result.failure()
        }
        val editor = editor()
        awaitBothFailed()

        editor.animate()
        settle()

        assertEquals(2, searches.get())
    }

    /** The analysis read the original, so the proxy made meanwhile is another file to read. */
    @Test
    fun aProxyMadeDuringTheAnalysisCountsAsAnotherFile() {
        original.writeBytes(ByteArray(64))
        firstAnalysis = {
            // The stop check is asked after the analysis has failed, and here the proxy lands.
            stabilizer.prepare(asset) {
                makeProxy()
                false
            }
            ListenableWorker.Result.failure()
        }
        val editor = editor()
        awaitBothFailed()

        editor.animate()
        settle()

        assertEquals(2, analyses.get())
    }

    @Test
    fun anEditLeavesASearchAndAnAnalysisThatRunAlone() {
        firstSearch = { never.await() }
        firstAnalysis = { never.await() }
        val editor = editor()
        await("both to start") { searches.get() == 1 && analyses.get() == 1 }
        settle()

        editor.animate()
        settle()

        assertStarted(searches = 1, analyses = 1)
    }

    @Test
    fun theStrengthSliderStartsNoFailedAnalysis() {
        val editor = editor()
        awaitBothFailed()

        editor.setStabilize(CLIP, Stabilization(80))
        settle()

        assertStarted(searches = 1, analyses = 1)
        assertEquals(setOf(MEDIA), stabilizer.failed.value)
    }

    @Test
    fun turningStabilizeOnStartsTheFailedAnalysisAgain() {
        val editor = editor()
        awaitBothFailed()

        editor.setStabilize(CLIP, null)
        settle()
        assertStarted(searches = 1, analyses = 1)

        editor.setStabilize(CLIP, Stabilization())
        settle()
        assertStarted(searches = 1, analyses = 2)
    }

    /** The analysis says it failed a moment before its work has ended. */
    @Test
    fun tryAgainTakesThePlaceOfAnAnalysisThatIsStillEnding() {
        firstAnalysis = {
            stabilizer.prepare(asset)
            never.await()
        }
        val editor = editor()
        await("the analysis to fail") { MEDIA in stabilizer.failed.value }
        settle()

        editor.retryStabilize(CLIP)
        settle()

        assertEquals(2, analyses.get())
    }

    private fun worker(
        context: Context,
        params: WorkerParameters,
        work: suspend () -> ListenableWorker.Result,
    ): ListenableWorker = object : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = work()
    }

    private fun makeProxy() {
        cache.proxy(MEDIA).apply { parentFile!!.mkdirs() }.writeText("proxy")
    }

    /** An edit that has nothing to do with the cutout or the stabilization. */
    private fun EditorViewModel.animate() = setAnimation(CLIP, Animation(enter = "fade"))

    private fun assertStarted(searches: Int, analyses: Int) = assertEquals(
        "searches and analyses",
        searches to analyses,
        this.searches.get() to this.analyses.get(),
    )

    /** Waits until the search and the analysis the editor opened with have failed. */
    private fun awaitBothFailed() {
        await("both to fail") {
            searches.get() == 1 && analyses.get() == 1 &&
                ended(CutoutWorker.name(MEDIA)) && ended("stabilize-$MEDIA")
        }
        settle()
    }

    private fun ended(work: String): Boolean =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(work).get()
            .all { it.state.isFinished }

    private fun await(what: String, done: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        error("Waited in vain for $what")
    }

    /** Gives the editor the time to ask for what it will, and its works the time to end. */
    private fun settle() {
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        background.awaitIdle()
    }

    private fun editor(): EditorViewModel {
        val proxies = Proxies(context, cache)
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder()))
        val copies = SharedCopies(File(folder.root, "shared"))
        val recordings = Recordings(File(folder.root, Recordings.FOLDER))
        val editor = EditorViewModel(
            context = context,
            projects = projects,
            importer = MediaImporter(context, cache, proxies, copies, LastingAccess.of(context)),
            mediaCache = cache,
            proxies = proxies,
            voices = voices,
            analyzer = SoundAnalyzer(cache, voices),
            recorder = VoiceRecorder(context, recordings),
            cutouts = cutouts,
            stabilizer = stabilizer,
            reversedSounds = ReversedSounds(context, cache),
            reversedVideos = ReversedVideos(context, cache),
            decodedSounds = DecodedSounds(context, cache),
            appScope = background,
            savedState = SavedStateHandle(mapOf("projectId" to "lisbon")),
        )
        await("the project to open") { editor.state.value.project != null }
        return editor
    }

    /** Home's index, which the editor doesn't read. */
    private object NoIndex : ProjectIndexDao {
        override fun observeAll(): Flow<List<ProjectIndexEntry>> = flowOf(emptyList())

        override suspend fun get(id: String): ProjectIndexEntry? = null

        override suspend fun upsert(entry: ProjectIndexEntry) = Unit

        override suspend fun delete(id: String) = Unit
    }

    private companion object {
        const val MEDIA = "broken"
        const val CLIP = "clip"
    }
}
