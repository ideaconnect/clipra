package tech.idct.clipra.core.engine.export

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.Stabilizer
import tech.idct.clipra.core.engine.media.VoiceCleaner
import tech.idct.clipra.core.engine.render.PauseGate
import tech.idct.clipra.core.model.AudioSettings
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Cutout
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.model.Stabilization
import tech.idct.clipra.core.model.VoiceCleanup
import tech.idct.clipra.core.model.VoiceEngine
import tech.idct.clipra.core.model.export.ExportSettings
import tech.idct.clipra.core.models.ModelStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A pause during the export's preparation (#323): [ExportRenderer.render] holds the work it does
 * itself before the render while the gate is closed, and a cancel ends that hold, also when
 * nobody opens the gate.
 *
 * Robolectric reads no media, so every step tried here fails, and what it leaves behind shows
 * whether the export tried it: a stabilization analysis puts its media into [Stabilizer.failed]
 * (`StabilizerPrepareAllTest.aMediaThatCantBeReadIsFailed`), a voice cleanup and the speech
 * finding make the cache's voice folder before they decode, a reversed sound makes its folder
 * before it decodes, and the masks throw the segmenter's missing native library. The loudness
 * measuring leaves nothing, so it has no test here. Nothing here reaches the stop checks inside
 * the voice, mask and sound copy steps; those run only in the instrumented tests. The render
 * never gets past Transformer here, since nothing runs the main looper it starts on, so every
 * test that gets that far ends it with a cancel.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ExportPreparationPauseTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cache by lazy { MediaCache(folder.newFolder("cache")) }
    private val stabilizer by lazy { Stabilizer(context, cache) }

    /** The exports' own scope: a render that never ends must not hold up the test's end. */
    private val exports = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        exports.cancel()
    }

    private fun media(id: String, kind: MediaKind = MediaKind.Video) = MediaAsset(
        id = id,
        uri = "file:///nowhere/$id.mp4",
        kind = kind,
        durationUs = 2_000_000,
        width = 1920,
        height = 1080,
        hasAudio = true,
    )

    private fun clip(asset: MediaAsset) = Clip(
        id = "c",
        type = if (asset.kind == MediaKind.Audio) ClipType.Audio else ClipType.Video,
        startUs = 0,
        durationUs = 2_000_000,
        source = MediaRef(asset.id, 0, 2_000_000),
    )

    private fun project(asset: MediaAsset, clip: Clip) = Project(
        id = "p",
        name = "Paused",
        media = listOf(asset),
        layers = listOf(Layer("L1", clips = listOf(clip))),
    )

    /** A project of one stabilized clip of [asset]. */
    private fun stabilized(asset: MediaAsset) =
        project(asset, clip(asset).copy(stabilize = Stabilization()))

    /**
     * Renders [project] in [exports] with [renderer]; the deferred gets what the render threw
     * (a cancel's exception included), or null.
     */
    private fun export(
        project: Project,
        gate: PauseGate,
        renderer: ExportRenderer = ExportRenderer(context, cache, stabilizer = stabilizer),
    ): Deferred<Throwable?> = exports.async {
        runCatching { renderer.render(project, ExportSettings(), gate) {} }.exceptionOrNull()
    }

    /** T2: nothing is tried while the gate is closed, and the analysis runs once it opens. */
    @Test
    fun aPausedExportAnalysesNothingUntilItResumes() = runBlocking {
        val gate = PauseGate().apply { close() }
        val export = export(stabilized(media("shaky")), gate)

        delay(HOLD_MS)
        assertEquals(
            "The analysis ran while the export was paused",
            emptySet<String>(),
            stabilizer.failed.value,
        )

        gate.open()
        withTimeout(ENDS_WITHIN_MS) { stabilizer.failed.first { "shaky" in it } }
        export.cancel()
        withTimeout(ENDS_WITHIN_MS) { export.join() }
    }

    /**
     * T3: a paused export holds no lock of a media it has not started, so a second prepare of
     * that media returns while it is paused; a cancel, as `ExportManager.cancel` does it (cancel,
     * then open the gate), ends the render without analysing anything.
     */
    @Test
    fun aCancelWhilePausedEndsTheExportWhichHeldNoMedia() = runBlocking {
        val gate = PauseGate().apply { close() }
        val asset = media("shaky")
        val export = export(stabilized(asset), gate)
        delay(HOLD_MS)

        // The paused export holds no lock of this media, so this prepare takes it; under
        // Robolectric the media has no frame count, so its analysis ends at once, and the
        // `{ true }` check keeps it out of `failed`. Not a child of the test, so that a lock
        // held by the paused export fails the test, not hangs it.
        val second = exports.async { stabilizer.prepare(asset) { true } }
        assertFalse(withTimeout(ENDS_WITHIN_MS) { second.await() })

        export.cancel()
        gate.open()
        withTimeout(ENDS_WITHIN_MS) { export.join() }
        assertEquals(
            "The cancelled export analysed the media",
            emptySet<String>(),
            stabilizer.failed.value,
        )
    }

    /**
     * T3, inside a media: a pause that holds an analysis at a batch of frames holds the media's
     * lock, so a second prepare of it waits; the cancel releases both, and a stopped analysis
     * does not count as one that failed.
     */
    @Test
    fun aPauseInsideAnAnalysisHoldsItsMediaUntilTheCancel() {
        val asset = media("held")
        // With a frame count and a duration the analysis gets as far as its first batch of
        // frames, where it asks the stop check. It never decodes one here.
        val proxy = cache.proxy(asset.id).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(16))
        }
        ShadowMediaMetadataRetriever.addMetadata(
            proxy.path,
            MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT,
            "24",
        )
        ShadowMediaMetadataRetriever.addMetadata(
            proxy.path,
            MediaMetadataRetriever.METADATA_KEY_DURATION,
            "1000",
        )
        val gate = PauseGate().apply { close() }
        val cancelled = AtomicBoolean(false)
        val export = CompletableFuture.supplyAsync {
            stabilizer.prepare(asset, gate.stopCheck { cancelled.get() })
        }
        val started = System.nanoTime()
        while (asset.id !in stabilizer.progress.value) {
            check(System.nanoTime() - started < ENDS_WITHIN_MS * 1_000_000) {
                "No analysis started"
            }
            Thread.sleep(10)
        }
        val second = CompletableFuture.supplyAsync { stabilizer.prepare(asset) { true } }

        Thread.sleep(HOLD_MS)
        assertFalse("The paused analysis ended", export.isDone)
        assertFalse("A second prepare got the paused media", second.isDone)

        // A direct caller of the analysis: nobody opens the gate.
        cancelled.set(true)
        assertFalse(export.get(ENDS_WITHIN_MS, TimeUnit.MILLISECONDS))
        assertFalse(second.get(ENDS_WITHIN_MS, TimeUnit.MILLISECONDS))
        assertEquals(emptySet<String>(), stabilizer.failed.value)
        assertTrue(gate.closed)
    }

    /**
     * T4: a cancel of the render's coroutine that nobody follows with an open (a direct caller
     * of `render`, as the instrumented tests are) still ends a paused export.
     */
    @Test
    fun aCancelWithoutAnOpenEndsAPausedExport() = runBlocking {
        val gate = PauseGate().apply { close() }
        val export = export(stabilized(media("shaky")), gate)
        delay(HOLD_MS)

        export.cancel()
        withTimeout(ENDS_WITHIN_MS) { export.join() }
        // It ended in the preparation: a cancel in Transformer's stage opens the gate.
        assertTrue("The render got past the preparation", gate.closed)
    }

    /** The voice cleanup waits at the gate before each clip. */
    @Test
    fun aPausedExportStartsNoVoiceCleanupUntilItResumes() = runBlocking {
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder("models")))
        val asset = media("voice", MediaKind.Audio)
        val cleanup = VoiceCleanup(engine = VoiceEngine.RNNoise)
        val project =
            project(asset, clip(asset).copy(audio = AudioSettings(voiceCleanup = cleanup)))
        // The folder the cleanup's decode makes first.
        val voiceFolder = cache.voiceRecorded(asset.id).parentFile!!
        val gate = PauseGate().apply { close() }
        val export = export(project, gate, ExportRenderer(context, cache, voices = voices))

        delay(HOLD_MS)
        assertFalse("The voice was decoded while the export was paused", voiceFolder.exists())

        gate.open()
        withTimeout(ENDS_WITHIN_MS) {
            while (!voiceFolder.exists()) delay(10)
        }
        export.cancel()
        withTimeout(ENDS_WITHIN_MS) { export.join() }
    }

    /** The person masks wait at the gate before each clip. */
    @Test
    fun aPausedExportStartsNoMasksUntilItResumes() = runBlocking {
        val asset = media("person")
        val project = project(asset, clip(asset).copy(cutout = Cutout()))
        val gate = PauseGate().apply { close() }
        val renderer = ExportRenderer(context, cache, cutouts = Cutouts(context, cache))
        val export = export(project, gate, renderer)

        delay(HOLD_MS)
        assertFalse("The masks were tried while the export was paused", export.isCompleted)

        gate.open()
        val thrown = withTimeout(ENDS_WITHIN_MS) { export.await() }
        // The segmenter's native library, which Robolectric lacks: the masks were tried.
        assertTrue("Expected the segmenter's missing library, got $thrown", thrown is LinkageError)
    }

    /** The speech of a voice that ducks the others waits at the gate before each clip. */
    @Test
    fun aPausedExportFindsNoSpeechUntilItResumes() = runBlocking {
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder("models")))
        val asset = media("talk", MediaKind.Audio)
        val project = project(asset, clip(asset).copy(audio = AudioSettings(ducking = 12f)))
        // The folder the speech finding's decode makes first.
        val voiceFolder = cache.voiceRecorded(asset.id).parentFile!!
        val gate = PauseGate().apply { close() }
        val export = export(project, gate, ExportRenderer(context, cache, voices = voices))

        delay(HOLD_MS)
        assertFalse("The speech was read while the export was paused", voiceFolder.exists())

        gate.open()
        withTimeout(ENDS_WITHIN_MS) {
            while (!voiceFolder.exists()) delay(10)
        }
        export.cancel()
        withTimeout(ENDS_WITHIN_MS) { export.join() }
    }

    /** The reversed sounds wait at the gate before each clip. */
    @Test
    fun aPausedExportReversesNoSoundUntilItResumes() = runBlocking {
        val asset = media("backwards", MediaKind.Audio)
        val project = project(asset, clip(asset).copy(speed = Speed(reverse = true)))
        // A sound to reverse: the original is missing, so the proxy's is read. Robolectric
        // decodes none, but the folder of the reversed file is made first.
        cache.proxy(asset.id).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(16))
        }
        val reversedFolder = cache.reversedSound(asset.id, 0, 2_000_000).parentFile!!
        val gate = PauseGate().apply { close() }
        val export = export(project, gate, ExportRenderer(context, cache))

        delay(HOLD_MS)
        assertFalse("A sound was reversed while the export was paused", reversedFolder.exists())

        gate.open()
        withTimeout(ENDS_WITHIN_MS) {
            while (!reversedFolder.exists()) delay(10)
        }
        export.cancel()
        withTimeout(ENDS_WITHIN_MS) { export.join() }
    }

    private companion object {
        /** Long enough for an export that does not wait to have tried its media. */
        const val HOLD_MS = 600L

        /** One wake of the gate is 200 ms; the rest is margin for a busy machine. */
        const val ENDS_WITHIN_MS = 3_000L
    }
}
