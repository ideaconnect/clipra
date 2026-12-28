package tech.idct.clipra.core.engine.export

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import tech.idct.clipra.core.engine.render.PauseGate
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.export.ExportSettings
import tech.idct.clipra.core.model.export.SoundFormat
import java.io.File
import java.time.Duration
import kotlin.math.abs

/**
 * Time left (#183) should count only from the render's first progress (#319): neither the wait
 * for a cancelled export nor the preparation `render` does first (voices, masks, the
 * stabilization analysis, sound copies) should inflate it, and a pause before the first progress
 * should not either.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ExportManagerTimeLeftTest {

    /** A single 50 s photo clip: constant work per second, so the work done equals the progress. */
    private fun project() = Project(
        id = "p",
        name = "Lisbon weekend",
        layers = listOf(
            Layer(
                id = "L1",
                clips = listOf(
                    Clip(id = "c1", type = ClipType.Photo, startUs = 0, durationUs = 50_000_000),
                ),
            ),
        ),
    )

    /** 50 s of music, with an adjustment over its first half (#523). */
    private fun sound() = Project(
        id = "p",
        name = "Lisbon weekend",
        media = listOf(MediaAsset("fado", "content://1", MediaKind.Audio, hasAudio = true)),
        layers = listOf(
            Layer(
                id = "L1",
                clips = listOf(
                    Clip("a", ClipType.Audio, 0, 50_000_000, MediaRef("fado", 0, 50_000_000)),
                ),
            ),
            Layer("L2", clips = listOf(Clip("adj", ClipType.Adjustment, 0, 25_000_000))),
        ),
    )

    /** Stands in for Transformer: [script] gets the manager's own progress callback. */
    private class ScriptedSteps : ExportSteps {
        var script: suspend ((Float) -> Unit) -> Unit = { it(0f) }

        override suspend fun render(
            project: Project,
            settings: ExportSettings,
            gate: PauseGate,
            onProgress: (Float) -> Unit,
        ): ExportRenderer.Rendered {
            script(onProgress)
            return ExportRenderer.Rendered(File("export-${project.id}.mp4"), 1920, 1080)
        }

        override suspend fun publish(
            file: File,
            displayName: String,
            sound: SoundFormat?,
            inserted: (Uri) -> Unit,
            deleted: (Uri) -> Unit,
        ): Uri = Uri.parse("content://media/external/file/0")

        override suspend fun displayName(uri: Uri): String = "video.mp4"

        override suspend fun saveExtras(
            project: Project,
            settings: ExportSettings,
            video: File,
            baseName: String,
            inserted: (Uri) -> Unit,
            deleted: (Uri) -> Unit,
        ): List<SavedExtra> = emptyList()

        override suspend fun delete(uri: Uri) = Unit
    }

    /** Renders 50 s at 2 % a second, from 1 % to 100 %, recording `secondsLeft` at each percent. */
    private fun renderLoop(
        manager: ExportManager,
        onProgress: (Float) -> Unit,
        secondsAt: MutableMap<Int, Int?>,
    ) {
        for (percent in 1..50) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            onProgress(percent / 50f)
            secondsAt[percent] = (manager.state.value as ExportState.Running).secondsLeft
        }
    }

    /** [actual] is within 25 % of [expected], the real time left it should track. */
    private fun assertWithin25Percent(expected: Int, actual: Int?, label: String) {
        assertTrue("$label: no estimate yet", actual != null)
        val diff = abs(actual!! - expected)
        assertTrue("$label: expected about $expected, got $actual", diff <= expected * 0.25)
    }

    /**
     * A sound is the same work all along (#523), so its time left follows the time: by the work
     * of a picture, the adjustment's half would count for more and say 19 s here.
     */
    @Test
    fun aSoundsTimeLeftFollowsTheTime() = runTest {
        val steps = ScriptedSteps()
        val manager = ExportManager(steps, backgroundScope)
        val secondsAt = mutableMapOf<Int, Int?>()
        steps.script = { onProgress ->
            onProgress(0f)
            renderLoop(manager, onProgress, secondsAt)
        }

        manager.start(sound(), ExportSettings())
        runCurrent()

        assertEquals(25, secondsAt[25])
        assertEquals(10, secondsAt[40])
    }

    /** T1: 30 s of preparation, then the render. */
    @Test
    fun theClockStartsAtTheFirstProgressNotAtStart() = runTest {
        val steps = ScriptedSteps()
        val manager = ExportManager(steps, backgroundScope)
        val secondsAt = mutableMapOf<Int, Int?>()
        steps.script = { onProgress ->
            ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
            onProgress(0f)
            renderLoop(manager, onProgress, secondsAt)
        }

        manager.start(project(), ExportSettings())
        runCurrent()

        assertWithin25Percent(49, secondsAt[1], "at 2 %")
        assertWithin25Percent(25, secondsAt[25], "at 50 %")
    }

    /** T2a: paused for 15 s in the middle of a 20 s preparation, resumed before the first progress. */
    @Test
    fun aPauseDuringThePreparationResumedBeforeTheFirstProgressDoesNotCount() = runTest {
        val steps = ScriptedSteps()
        val manager = ExportManager(steps, backgroundScope)
        val secondsAt = mutableMapOf<Int, Int?>()
        steps.script = { onProgress ->
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            manager.pause()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(15))
            manager.resume()
            ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
            onProgress(0f)
            renderLoop(manager, onProgress, secondsAt)
        }

        manager.start(project(), ExportSettings())
        runCurrent()

        assertWithin25Percent(49, secondsAt[1], "at 2 %")
        assertWithin25Percent(25, secondsAt[25], "at 50 %")
    }

    /**
     * T2b: paused during the preparation; the first progress comes while paused; resumed 15 s
     * later, with another poll right after the resume.
     */
    @Test
    fun aPauseWhileTheFirstProgressArrivesStartsTheClockAtTheResume() = runTest {
        val steps = ScriptedSteps()
        val manager = ExportManager(steps, backgroundScope)
        val secondsAt = mutableMapOf<Int, Int?>()
        steps.script = { onProgress ->
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
            manager.pause()
            onProgress(0f)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(15))
            manager.resume()
            onProgress(0f)
            renderLoop(manager, onProgress, secondsAt)
        }

        manager.start(project(), ExportSettings())
        runCurrent()

        assertWithin25Percent(49, secondsAt[1], "at 2 %")
        assertWithin25Percent(25, secondsAt[25], "at 50 %")
    }

    /**
     * T3: export A is cancelled during its preparation and holds on in a NonCancellable tail
     * until 10 s after B starts. B renders without preparation.
     */
    @Test
    fun aCancelledExportsWaitDoesNotStartTheNextOnesClock() = runTest {
        val steps = ScriptedSteps()
        val manager = ExportManager(steps, backgroundScope)
        val hold = CompletableDeferred<Unit>()
        val tail = CompletableDeferred<Unit>()

        // A: cancelled while it prepares, and holds on in a NonCancellable tail, as a blocking
        // copy would.
        steps.script = {
            try {
                hold.await()
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { tail.await() }
                throw cancelled
            }
        }
        manager.start(project(), ExportSettings())
        runCurrent()
        manager.cancel()
        runCurrent()

        // B starts while A's tail is still running, and renders without any preparation of its
        // own.
        val secondsAt = mutableMapOf<Int, Int?>()
        steps.script = { onProgress ->
            onProgress(0f)
            renderLoop(manager, onProgress, secondsAt)
        }
        manager.start(project(), ExportSettings())
        runCurrent()

        // A's tail ends 10 s after B started.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(10))
        tail.complete(Unit)
        runCurrent()

        assertWithin25Percent(49, secondsAt[1], "at 2 %")
        assertWithin25Percent(25, secondsAt[25], "at 50 %")
    }

    /**
     * T4: a second export after a finished one. A renders and finishes, then B renders with
     * 30 s of preparation. Catches a `start()` that does not reset the clock-started flag.
     */
    @Test
    fun aSecondExportGetsItsOwnClock() = runTest {
        val steps = ScriptedSteps()
        val manager = ExportManager(steps, backgroundScope)

        // A: renders and finishes right away.
        steps.script = { onProgress -> onProgress(1f) }
        manager.start(project(), ExportSettings())
        runCurrent()
        assertTrue(manager.state.value is ExportState.Done)

        // B: 30 s of preparation, then the render.
        val secondsAt = mutableMapOf<Int, Int?>()
        steps.script = { onProgress ->
            ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
            onProgress(0f)
            renderLoop(manager, onProgress, secondsAt)
        }
        manager.start(project(), ExportSettings())
        runCurrent()

        assertWithin25Percent(49, secondsAt[1], "at 2 %")
        assertWithin25Percent(25, secondsAt[25], "at 50 %")
    }
}
