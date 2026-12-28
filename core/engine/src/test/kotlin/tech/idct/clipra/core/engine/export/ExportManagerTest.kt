package tech.idct.clipra.core.engine.export

import android.content.ContentValues
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import tech.idct.clipra.core.engine.render.PauseGate
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.export.ExportExtra
import tech.idct.clipra.core.model.export.ExportSettings
import tech.idct.clipra.core.model.export.SoundFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.cancellation.CancellationException

/**
 * Cancel saves nothing (#287): whatever step the export is in, it ends with the state idle, one
 * Cancelled event and every file it put into MediaStore deleted again, also when the step fails
 * after the cancel. A new export waits for the cancelled one to end.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ExportManagerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private enum class Step { Render, Publish, Named, Extras }

    /** How an export ends. */
    private enum class End { Done, Failed, Cancelled }

    /** What the fake does in one export. */
    private class Plan(
        /** The step the export waits in, until [go] completes or the export is cancelled. */
        val holdIn: Step? = null,
        val go: CompletableDeferred<Unit> = CompletableDeferred(),
        /** Once cancelled, the step works on until this completes, as a blocking copy does. */
        val tail: CompletableDeferred<Unit>? = null,
        /** Once cancelled, the step reports progress and fails, as a late error would. */
        val failsAfterCancel: Boolean = false,
        /** Once cancelled, the step returns as if it had not seen the cancel. */
        val returnsAfterCancel: Boolean = false,
    )

    /** Stands in for Transformer and MediaStore, with a ledger of the URIs it hands out. */
    private inner class FakeSteps : ExportSteps {
        /** By project id, read when the export's step starts. */
        val plans = mutableMapOf<String, Plan>()
        val renders = mutableListOf<String>()
        val inserted = mutableListOf<Uri>()
        val deleted = mutableListOf<Uri>()

        /** For each published video, whether its cache file was there when it was published. */
        val renderedThere = mutableListOf<Boolean>()

        /** The name and, for a sound file (#523), the format each export was published with. */
        val published = mutableListOf<Pair<String, SoundFormat?>>()

        /** The settings each render got. */
        val rendered = mutableListOf<ExportSettings>()
        var reached: Step? = null
        private var exporting = ""
        private var progress: (Float) -> Unit = {}
        private var next = 0

        override suspend fun render(
            project: Project,
            settings: ExportSettings,
            gate: PauseGate,
            onProgress: (Float) -> Unit,
        ): ExportRenderer.Rendered {
            exporting = project.id
            progress = onProgress
            renders += project.id
            rendered += settings
            // As the real one does: the project's cache file, made again.
            val file = File(folder.root, "exports/${project.id}.mp4").apply {
                parentFile?.mkdirs()
                delete()
                writeText("video")
            }
            hold(Step.Render)
            return ExportRenderer.Rendered(file, 1920, 1080)
        }

        override suspend fun publish(
            file: File,
            displayName: String,
            sound: SoundFormat?,
            inserted: (Uri) -> Unit,
            deleted: (Uri) -> Unit,
        ): Uri {
            renderedThere += file.exists()
            published += displayName to sound
            val uri = insert(inserted)
            hold(Step.Publish)
            return uri
        }

        override suspend fun displayName(uri: Uri): String {
            hold(Step.Named)
            return "video.mp4"
        }

        override suspend fun saveExtras(
            project: Project,
            settings: ExportSettings,
            video: File,
            baseName: String,
            inserted: (Uri) -> Unit,
            deleted: (Uri) -> Unit,
        ): List<SavedExtra> {
            val cover = insert(inserted)
            hold(Step.Extras)
            val captions = insert(inserted)
            return listOf(
                SavedExtra(ExportExtra.Cover, "$baseName.jpg", cover.toString()),
                SavedExtra(ExportExtra.Captions, "$baseName.srt", captions.toString()),
            )
        }

        override suspend fun delete(uri: Uri) {
            deleted += uri
        }

        private fun insert(inserted: (Uri) -> Unit): Uri =
            Uri.parse("content://media/external/file/${next++}").also {
                this.inserted += it
                inserted(it)
            }

        private suspend fun hold(step: Step) {
            reached = step
            val plan = plans[exporting] ?: return
            if (plan.holdIn != step) return
            val progress = progress
            try {
                plan.go.await()
            } catch (cancelled: CancellationException) {
                plan.tail?.let { withContext(NonCancellable) { it.await() } }
                if (plan.returnsAfterCancel) return
                if (!plan.failsAfterCancel) throw cancelled
                progress(0.9f)
                throw ExportFailedException(ExportFailure.Storage)
            }
        }
    }

    /**
     * A stand-in for MediaStore that counts delete attempts per URI and models "gone": the first
     * delete of a row succeeds, a later one throws [SecurityException], as Android 10 does on a
     * row that is no longer there (#308). [forceFailOnce] and [forceFailAlways] let a test make
     * an otherwise successful delete fail instead, to reach the cases where [MediaStoreFiles.save]
     * 's own delete throws.
     */
    private class CountingRows : MediaStoreFiles.Rows {
        private var next = 0
        private val gone = mutableSetOf<Uri>()
        private val failOnce = mutableSetOf<Uri>()
        private val failAlways = mutableSetOf<Uri>()

        /** How many times [delete] was asked for each URI, successful or not. */
        val deletes = mutableMapOf<Uri, Int>()

        /** The next delete of [uri] throws; the one after it may succeed. */
        fun forceFailOnce(uri: Uri) {
            failOnce += uri
        }

        /** Every delete of [uri] throws; the row is never marked gone. */
        fun forceFailAlways(uri: Uri) {
            failAlways += uri
        }

        override fun insert(collection: Uri, values: ContentValues): Uri =
            Uri.withAppendedPath(collection, "${next++}")

        override fun openOutputStream(uri: Uri): OutputStream = ByteArrayOutputStream()

        override fun update(uri: Uri, values: ContentValues) = Unit

        override fun delete(uri: Uri) {
            deletes[uri] = (deletes[uri] ?: 0) + 1
            if (uri in failAlways || failOnce.remove(uri)) {
                throw SecurityException("no access to $uri")
            }
            if (!gone.add(uri)) throw SecurityException("no access to $uri")
        }
    }

    /**
     * Calls [onRead] on its first read, as a cancel in the middle of a copy would; ends right
     * after.
     */
    private class CancelOnRead(private val onRead: () -> Unit) : InputStream() {
        private var read = false

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (read) return -1
            read = true
            onRead()
            return 0
        }
    }

    /**
     * Stands in for Transformer and MediaStore with a real [MediaStoreFiles] over [CountingRows],
     * so that a cancel or a failed write deletes a row through [MediaStoreFiles.save] itself, the
     * way a real export does (#308). [videoWrite] and [extraWrites] are set by a test before the
     * export starts; [onVideoInserted] lets a test shape the video's own row once its URI is known.
     */
    private inner class RealFilesSteps(scheduler: TestCoroutineScheduler) : ExportSteps {
        val rows = CountingRows()
        private val files = MediaStoreFiles(rows, StandardTestDispatcher(scheduler))
        private val collection = Uri.parse("content://media/external/video/media")

        /** Every URI this export's rows got, in the order they were inserted. */
        val insertedUris = mutableListOf<Uri>()

        var onVideoInserted: (Uri) -> Unit = {}
        var videoWrite: suspend (OutputStream) -> Unit = { out -> out.write(ByteArray(10)) }
        var extraWrites: List<suspend (OutputStream) -> Unit> = emptyList()

        override suspend fun render(
            project: Project,
            settings: ExportSettings,
            gate: PauseGate,
            onProgress: (Float) -> Unit,
        ) = ExportRenderer.Rendered(File("video.mp4"), 1920, 1080)

        override suspend fun publish(
            file: File,
            displayName: String,
            sound: SoundFormat?,
            inserted: (Uri) -> Unit,
            deleted: (Uri) -> Unit,
        ): Uri = files.save(
            collection,
            ContentValues(),
            inserted = { uri ->
                track(uri, inserted)
                onVideoInserted(uri)
            },
            deleted = deleted,
            write = videoWrite,
        )

        override suspend fun displayName(uri: Uri): String = "video.mp4"

        override suspend fun saveExtras(
            project: Project,
            settings: ExportSettings,
            video: File,
            baseName: String,
            inserted: (Uri) -> Unit,
            deleted: (Uri) -> Unit,
        ): List<SavedExtra> = extraWrites.mapIndexedNotNull { i, write ->
            try {
                val uri = files.save(
                    collection,
                    ContentValues(),
                    { track(it, inserted) },
                    deleted,
                    write,
                )
                val extra = ExportExtra.entries[i % ExportExtra.entries.size]
                SavedExtra(extra, "extra$i", uri.toString())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }

        override suspend fun delete(uri: Uri) {
            rows.delete(uri)
        }

        private fun track(uri: Uri, inserted: (Uri) -> Unit) {
            insertedUris += uri
            inserted(uri)
        }
    }

    private fun project(id: String) = Project(id = id, name = "Lisbon weekend")

    /** 42 s of music and nothing to see (#523). */
    private fun sound(id: String) = Project(
        id = id,
        name = "Lisbon weekend",
        media = listOf(MediaAsset("fado", "content://1", MediaKind.Audio, hasAudio = true)),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip("a", ClipType.Audio, 0, 42_000_000, MediaRef("fado", 0, 42_000_000)),
                ),
            ),
        ),
    )

    private fun TestScope.exports(): Pair<ExportManager, FakeSteps> {
        val steps = FakeSteps()
        return ExportManager(steps, backgroundScope) to steps
    }

    private fun TestScope.eventsOf(manager: ExportManager): List<ExportEvent> {
        val events = mutableListOf<ExportEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            manager.events.toList(events)
        }
        return events
    }

    /** Starts an export, cancels it in [step] and checks that it saved nothing. */
    private fun cancelIn(
        step: Step,
        failsAfterCancel: Boolean = false,
        returns: Boolean = false,
        project: Project = project("p"),
    ) = runTest {
        val (manager, steps) = exports()
        val events = eventsOf(manager)
        steps.plans["p"] = Plan(
            holdIn = step,
            failsAfterCancel = failsAfterCancel,
            returnsAfterCancel = returns,
        )

        manager.start(project, ExportSettings())
        runCurrent()
        assertEquals(step, steps.reached)
        manager.cancel()
        runCurrent()

        assertEquals("$step", ExportState.Idle, manager.state.value)
        assertEquals("$step", listOf(ExportEvent.Started, ExportEvent.Cancelled), events)
        assertEquals("$step: the URIs handed out", steps.inserted, steps.deleted)
        if (step != Step.Render || returns) {
            assertTrue("$step", steps.inserted.isNotEmpty())
            assertFalse("$step", File(folder.root, "exports/p.mp4").exists())
        }
    }

    @Test
    fun aCancelDuringTheRenderSavesNothing() = cancelIn(Step.Render)

    @Test
    fun aCancelWhileTheVideoIsPublishedDeletesIt() = cancelIn(Step.Publish)

    @Test
    fun aCancelAfterTheVideoIsPublishedDeletesIt() = cancelIn(Step.Named)

    @Test
    fun aCancelWhileTheExtrasAreSavedDeletesTheVideoAndThem() = cancelIn(Step.Extras)

    @Test
    fun aStepThatFailsAfterTheCancelIsNoFailure() {
        for (step in Step.entries) cancelIn(step, failsAfterCancel = true)
    }

    /** A step that doesn't check for the cancel: the export still ends cancelled. */
    @Test
    fun aStepThatMissesTheCancelSavesNothing() {
        for (step in Step.entries) cancelIn(step, returns = true)
    }

    /**
     * A project that is only sound (#523) is a .wav from the start, published as one, and done
     * says so. MP3 can't be written yet, so it falls back; the rate is as chosen.
     */
    @Test
    fun aProjectThatIsOnlySoundBecomesASoundFile() = runTest {
        val (manager, steps) = exports()
        val plan = Plan(holdIn = Step.Render)
        steps.plans["p"] = plan

        manager.start(
            sound("p"),
            ExportSettings(soundFormat = SoundFormat.Mp3, soundRate = 44_100),
        )
        runCurrent()
        val running = manager.state.value as ExportState.Running
        assertTrue(running.soundOnly)
        assertEquals("lisbon-weekend.wav", running.fileName)
        assertEquals(42_000_000, running.durationUs)
        val wav = ExportSettings(soundRate = 44_100)
        assertEquals(listOf(wav), steps.rendered)
        plan.go.complete(Unit)
        runCurrent()

        assertEquals(listOf<Any>("lisbon-weekend.wav" to SoundFormat.Wav), steps.published)
        val done = manager.state.value as ExportState.Done
        assertTrue(done.soundOnly)
        assertEquals("audio/x-wav", done.mimeType)
        assertEquals(wav, done.settings)
        assertFalse(done.captionsBurnedIn)
    }

    /** The same project with a photo on it is a video as before. */
    @Test
    fun aProjectWithAPictureStaysAVideo() = runTest {
        val (manager, steps) = exports()
        val photo = Clip("photo", ClipType.Photo, 0, 1_000_000)
        val seen = sound("p").let {
            it.copy(layers = it.layers + Layer("L2", clips = listOf(photo)))
        }
        val mp3 = ExportSettings(soundFormat = SoundFormat.Mp3)

        manager.start(seen, mp3)
        runCurrent()

        assertEquals(listOf<Any>("lisbon-weekend.mp4" to null), steps.published)
        val done = manager.state.value as ExportState.Done
        assertFalse(done.soundOnly)
        assertEquals("video/mp4", done.mimeType)
        // Its sound file's settings are left as they are for when it has no picture again.
        assertEquals(mp3, done.settings)
    }

    @Test
    fun aCancelledSoundSavesNothing() {
        for (step in Step.entries) cancelIn(step, project = sound("p"))
    }

    @Test
    fun aSoundThatFailsSaysItWasASound() = runTest {
        val (manager, steps) = exports()
        val plan = Plan(holdIn = Step.Render)
        steps.plans["p"] = plan

        manager.start(sound("p"), ExportSettings())
        runCurrent()
        plan.go.completeExceptionally(ExportFailedException(ExportFailure.MissingMedia))
        runCurrent()

        val failed = manager.state.value as ExportState.Failed
        assertEquals(ExportFailure.MissingMedia, failed.failure)
        assertTrue(failed.soundOnly)
    }

    @Test
    fun aFinishedExportKeepsItsFiles() = runTest {
        val (manager, steps) = exports()
        val events = eventsOf(manager)

        manager.start(project("p"), ExportSettings())
        runCurrent()

        val done = manager.state.value as ExportState.Done
        assertEquals("video.mp4", done.fileName)
        assertEquals(2, done.extras.size)
        assertEquals(listOf(ExportEvent.Started, ExportEvent.Finished), events)
        assertEquals(3, steps.inserted.size)
        assertFalse(File(folder.root, "exports/p.mp4").exists())
        // A cancel after the end changes nothing.
        manager.cancel()
        runCurrent()
        assertTrue(manager.state.value is ExportState.Done)
        assertTrue(steps.deleted.isEmpty())
    }

    @Test
    fun aStepThatFailsWithoutACancelFails() = runTest {
        val (manager, steps) = exports()
        val events = eventsOf(manager)
        val plan = Plan(holdIn = Step.Publish)
        steps.plans["p"] = plan

        manager.start(project("p"), ExportSettings())
        runCurrent()
        plan.go.completeExceptionally(ExportFailedException(ExportFailure.Storage))
        runCurrent()

        assertEquals(ExportFailure.Storage, (manager.state.value as ExportState.Failed).failure)
        assertEquals(listOf(ExportEvent.Started, ExportEvent.Failed), events)
    }

    /**
     * The same project exported again while the cancelled export still copies its video: the
     * new export renders only once the old one has ended, and the old one's late progress,
     * failure and cache file cleanup don't reach it.
     */
    @Test
    fun aNewExportWaitsForTheCancelledOne() = runTest {
        val (manager, steps) = exports()
        val events = eventsOf(manager)
        val tail = CompletableDeferred<Unit>()
        steps.plans["p"] = Plan(holdIn = Step.Publish, tail = tail, failsAfterCancel = true)
        manager.start(project("p"), ExportSettings())
        runCurrent()
        manager.cancel()
        runCurrent()

        manager.start(project("p"), ExportSettings())
        runCurrent()

        // The first export is still copying: no second render yet.
        assertEquals(listOf("p"), steps.renders)
        val second = Plan(holdIn = Step.Render)
        steps.plans["p"] = second
        tail.complete(Unit)
        runCurrent()

        assertEquals(listOf("p", "p"), steps.renders)
        val running = manager.state.value as ExportState.Running
        assertEquals(0f, running.progress, 0f)
        assertEquals(
            listOf(ExportEvent.Started, ExportEvent.Cancelled, ExportEvent.Started),
            events,
        )
        assertEquals(steps.inserted, steps.deleted)

        second.go.complete(Unit)
        runCurrent()

        assertTrue(manager.state.value is ExportState.Done)
        // The second export's own cache file was there when it was published.
        assertEquals(listOf(true, true), steps.renderedThere)
        assertEquals(
            listOf(
                ExportEvent.Started,
                ExportEvent.Cancelled,
                ExportEvent.Started,
                ExportEvent.Finished,
            ),
            events,
        )
    }

    /**
     * Two cancels in a row: export B is started and cancelled while the cancelled export A still
     * saves its extras. B still waits for A and then starts nothing, so export C renders only
     * once A has ended, and A's cache file cleanup can't delete C's file.
     */
    @Test
    fun anExportCancelledWhileItWaitsStillHoldsTheNextOneBack() = runTest {
        val (manager, steps) = exports()
        val events = eventsOf(manager)
        val tail = CompletableDeferred<Unit>()
        // A: cancelled while it saves the extras, works on until the tail ends.
        steps.plans["p"] = Plan(holdIn = Step.Extras, tail = tail)
        manager.start(project("p"), ExportSettings())
        runCurrent()
        manager.cancel()
        runCurrent()
        // B: started and cancelled while A still works.
        manager.start(project("p"), ExportSettings())
        runCurrent()
        manager.cancel()
        runCurrent()
        // C: started while A still works.
        val third = Plan(holdIn = Step.Render)
        steps.plans["p"] = third
        manager.start(project("p"), ExportSettings())
        runCurrent()

        // A is still saving its extras: no second render yet.
        assertEquals(listOf("p"), steps.renders)
        val insertedByA = steps.inserted.toList()
        assertEquals(2, insertedByA.size)
        tail.complete(Unit)
        runCurrent()
        third.go.complete(Unit)
        runCurrent()

        assertTrue(manager.state.value is ExportState.Done)
        // A and C rendered; B, cancelled while it waited, never did.
        assertEquals(listOf("p", "p"), steps.renders)
        // C's own cache file was there when it was published.
        assertEquals(listOf(true, true), steps.renderedThere)
        assertEquals(
            listOf(
                ExportEvent.Started,
                ExportEvent.Cancelled,
                ExportEvent.Started,
                ExportEvent.Cancelled,
                ExportEvent.Started,
                ExportEvent.Finished,
            ),
            events,
        )
        assertEquals(insertedByA, steps.deleted)
    }

    /**
     * Cancel during the video's copy: [MediaStoreFiles.save] deletes the row itself and takes it
     * out of the export's own list, so the manager's cleanup never sees it (#308).
     */
    @Test
    fun aCancelDuringTheVideosCopyDeletesItsRowOnceAndLogsNothing() = runTest {
        val steps = RealFilesSteps(testScheduler)
        val manager = ExportManager(steps, backgroundScope)
        steps.videoWrite = { out -> MediaStoreFiles.copy(CancelOnRead { manager.cancel() }, out) }

        manager.start(project("p"), ExportSettings())
        runCurrent()

        assertEquals(steps.insertedUris.associateWith { 1 }, steps.rows.deletes)
        assertEquals(emptyList<ShadowLog.LogItem>(), ShadowLog.getLogsForTag(EXPORT_MANAGER_TAG))
    }

    /**
     * The video saved and shown, then two extras: the first's write fails outright, the second is
     * cancelled during its copy. Every row, including the video the manager cleans up, is deleted
     * exactly once and nothing is left to warn about (#308).
     */
    @Test
    fun aFailedExtraAndACancelledOneDeleteEveryRowOnceAndLogNothing() = runTest {
        val steps = RealFilesSteps(testScheduler)
        val manager = ExportManager(steps, backgroundScope)
        steps.extraWrites = listOf(
            { _: OutputStream -> throw IOException("No space left") },
            { out: OutputStream -> MediaStoreFiles.copy(CancelOnRead { manager.cancel() }, out) },
        )

        manager.start(project("p"), ExportSettings())
        runCurrent()

        assertEquals(3, steps.insertedUris.size)
        assertEquals(steps.insertedUris.associateWith { 1 }, steps.rows.deletes)
        assertEquals(emptyList<ShadowLog.LogItem>(), ShadowLog.getLogsForTag(EXPORT_MANAGER_TAG))
    }

    /**
     * Cancel during the video's copy, and [MediaStoreFiles.save]'s own delete of its row throws:
     * the row stays in the export's list, so the manager's cleanup deletes it again, and that one
     * goes through (#308, item 2 of the description).
     */
    @Test
    fun aFailedDeleteInSaveLeavesTheRowToTheManager() = runTest {
        val steps = RealFilesSteps(testScheduler)
        val manager = ExportManager(steps, backgroundScope)
        lateinit var videoUri: Uri
        steps.onVideoInserted = { uri ->
            videoUri = uri
            steps.rows.forceFailOnce(uri)
        }
        steps.videoWrite = { out -> MediaStoreFiles.copy(CancelOnRead { manager.cancel() }, out) }

        manager.start(project("p"), ExportSettings())
        runCurrent()

        assertEquals(mapOf(videoUri to 2), steps.rows.deletes)
        assertEquals(emptyList<ShadowLog.LogItem>(), ShadowLog.getLogsForTag(EXPORT_MANAGER_TAG))
    }

    /**
     * The video saved and shown, then an extra cancelled during its copy: the manager's cleanup
     * deletes the video's row, and every delete of it throws, as a real leftover file would. That
     * warning is still logged (#308, item 4 of the description).
     */
    @Test
    fun aRealFailedDeleteOfTheVideoIsStillLogged() = runTest {
        val steps = RealFilesSteps(testScheduler)
        val manager = ExportManager(steps, backgroundScope)
        lateinit var videoUri: Uri
        steps.onVideoInserted = { uri ->
            videoUri = uri
            steps.rows.forceFailAlways(uri)
        }
        steps.extraWrites = listOf(
            { out: OutputStream -> MediaStoreFiles.copy(CancelOnRead { manager.cancel() }, out) },
        )

        manager.start(project("p"), ExportSettings())
        runCurrent()

        assertEquals(steps.insertedUris.associateWith { 1 }, steps.rows.deletes)
        val warnings = ShadowLog.getLogsForTag(EXPORT_MANAGER_TAG)
        assertEquals(1, warnings.size)
        assertEquals("Couldn't delete $videoUri of a cancelled export", warnings.single().msg)
    }

    /**
     * What the clean-up of a project's files asks (#494): an export runs, paused or not, in every
     * step until it is done, has failed or is cancelled.
     */
    @Test
    fun anExportRunsUntilItIsDoneFailedOrCancelled() = runTest {
        val (manager, steps) = exports()
        assertFalse(manager.isRunning)
        for (step in Step.entries) {
            for (end in End.entries) {
                val message = "$step, $end"
                val plan = Plan(holdIn = step)
                steps.plans["p"] = plan
                manager.start(project("p"), ExportSettings())
                val waiting = backgroundScope.launch { manager.awaitEnd() }
                runCurrent()
                assertEquals(message, step, steps.reached)
                assertTrue(message, manager.isRunning)
                assertFalse(message, waiting.isCompleted)

                manager.pause()
                runCurrent()
                assertTrue("$message, paused", manager.isRunning)
                assertFalse("$message, paused", waiting.isCompleted)

                when (end) {
                    End.Done -> plan.go.complete(Unit)

                    End.Failed -> plan.go.completeExceptionally(
                        ExportFailedException(ExportFailure.Storage),
                    )

                    End.Cancelled -> manager.cancel()
                }
                runCurrent()
                assertFalse(message, manager.isRunning)
                assertTrue(message, waiting.isCompleted)
            }
        }
    }

    private companion object {
        const val EXPORT_MANAGER_TAG = "ExportManager"
    }
}
