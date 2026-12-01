package tech.idct.clipra.core.engine.export

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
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
import tech.idct.clipra.core.engine.render.PauseGate
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.export.ExportExtra
import tech.idct.clipra.core.model.export.ExportSettings
import java.io.File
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
            inserted: (Uri) -> Unit,
        ): Uri {
            renderedThere += file.exists()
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

    private fun project(id: String) = Project(id = id, name = "Lisbon weekend")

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
    private fun cancelIn(step: Step, failsAfterCancel: Boolean = false, returns: Boolean = false) =
        runTest {
            val (manager, steps) = exports()
            val events = eventsOf(manager)
            steps.plans["p"] = Plan(
                holdIn = step,
                failsAfterCancel = failsAfterCancel,
                returnsAfterCancel = returns,
            )

            manager.start(project("p"), ExportSettings())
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
}
