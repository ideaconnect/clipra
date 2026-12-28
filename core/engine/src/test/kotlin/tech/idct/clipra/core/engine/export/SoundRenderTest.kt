package tech.idct.clipra.core.engine.export

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Looper
import androidx.media3.transformer.ExportException
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.PcmWav
import tech.idct.clipra.core.engine.media.Stabilizer
import tech.idct.clipra.core.engine.render.PauseGate
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Cutout
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Stabilization
import tech.idct.clipra.core.model.export.ExportSettings
import java.io.File
import java.time.Duration

/**
 * The export of a project that is only sound (#523): what it does before Transformer and, from a
 * WAV into a WAV, with it. That needs no codec, so Transformer runs here too. As in
 * [ExportPreparationPauseTest], a preparation that was tried shows by what it leaves.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SoundRenderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cache by lazy { MediaCache(folder.newFolder("cache")) }
    private val stabilizer by lazy { Stabilizer(context, cache) }

    /** The exports' own scope: a render that never ends must not hold up the test's end. */
    private val exports = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Where the projects here render to. */
    private val output by lazy { File(context.cacheDir, "exports/p.wav") }

    @After
    fun tearDown() {
        exports.cancel()
    }

    private val gone = MediaAsset(
        id = "gone",
        uri = "file:///nowhere/gone.mp4",
        kind = MediaKind.Video,
        durationUs = 2_000_000,
        width = 1920,
        height = 1080,
        hasAudio = true,
    )

    private fun project(clip: Clip, hidden: Boolean = false) = Project(
        id = "p",
        name = "Sound",
        media = listOf(gone),
        layers = listOf(Layer("L1", hidden = hidden, clips = listOf(clip))),
    )

    private fun clip(type: ClipType) = Clip("c", type, 0, 2_000_000, MediaRef("gone", 0, 2_000_000))

    private fun failureOf(project: Project): Throwable? = runCatching {
        runBlocking {
            ExportRenderer(
                context,
                cache,
                cutouts = Cutouts(context, cache),
                stabilizer = stabilizer,
            )
                .render(project, ExportSettings(), PauseGate()) {}
        }
    }.exceptionOrNull()

    /** A sound media in a file of [bytes]; the shadow's track says it lasts two seconds. */
    private fun sound(id: String, bytes: ByteArray): MediaAsset {
        val file = folder.newFile("$id.wav").apply { writeBytes(bytes) }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, RATE, 2)
        format.setLong(MediaFormat.KEY_DURATION, 2_000_000)
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(file.path), format, ByteArray(8))
        return MediaAsset(
            id = id,
            uri = Uri.fromFile(file).toString(),
            kind = MediaKind.Audio,
            durationUs = 2_000_000,
            hasAudio = true,
        )
    }

    /** A sound media of two seconds of silence in a WAV file. */
    private fun wav(id: String) =
        sound(id, PcmWav.header(RATE, 2, 2L * RATE) + ByteArray(2 * RATE * 4))

    /** A project of two seconds of each of [sounds], one after the other. */
    private fun inARow(sounds: List<MediaAsset>) = Project(
        id = "p",
        name = "Sound",
        media = sounds.distinct(),
        layers = listOf(
            Layer(
                "L1",
                clips = sounds.mapIndexed { i, asset ->
                    val source = MediaRef(asset.id, 0, 2_000_000)
                    Clip("c$i", ClipType.Audio, i * 2_000_000L, 2_000_000, source)
                },
            ),
        ),
    )

    /** The export of [project], on another thread: Transformer runs on the main one. */
    private fun export(project: Project, gate: PauseGate = PauseGate()) = exports.async {
        runCatching { ExportRenderer(context, cache).render(project, ExportSettings(), gate) {} }
    }

    /**
     * Runs the main looper until [done]. Transformer waits for time to pass, and the looper's
     * clock stands still until it is moved, so a plain idle would never end an export.
     */
    private fun runMainUntil(done: () -> Boolean) {
        val deadline = System.nanoTime() + TIMEOUT_NS
        while (!done()) {
            check(System.nanoTime() < deadline) { "Never got there" }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            Thread.sleep(1)
        }
    }

    /** What was written of the first clip goes when the second one fails (#526). */
    @Test
    fun aFailedSoundLeavesNoFile() {
        val noHeader = sound("broken", ByteArray(2 * RATE * 4))
        val export = export(inARow(listOf(wav("whole"), noHeader)))
        runMainUntil { export.isCompleted }
        val failure = runBlocking { export.await() }.exceptionOrNull() as? ExportFailedException
        assertEquals(ExportFailure.Other, failure?.failure)
        assertTrue("${failure?.cause}", failure?.cause is ExportException)
        assertFalse("${output.length()} bytes are left", output.exists())
    }

    /** Hidden layers draw nothing and still count for the project's length (#523). */
    @Test
    fun theSoundIsAsLongAsTheProject() {
        val photo = MediaAsset("photo", "file:///nowhere/photo.jpg", MediaKind.Photo)
        val still = Clip("still", ClipType.Photo, 0, 5_000_000, MediaRef(photo.id, 0, 5_000_000))
        val sound = inARow(listOf(wav("whole")))
        val project = sound.copy(
            media = sound.media + photo,
            layers = sound.layers + Layer("L2", hidden = true, clips = listOf(still)),
        )
        val export = export(project)
        runMainUntil { export.isCompleted }
        val file = runBlocking { export.await() }.getOrThrow().file
        assertEquals(5.0, (file.length() - PcmWav.HEADER) / (RATE * 4.0), 0.02)
    }

    /** What was written of a cancelled sound doesn't stay in the cache (#523). */
    @Test
    fun aCancelledSoundLeavesNoFile() {
        val gate = PauseGate()
        val whole = wav("whole")
        val export = export(inARow(List(30) { whole }), gate)
        runMainUntil { output.length() > 0 }
        // Held at the gate, it can't end before it is cancelled.
        gate.close()
        export.cancel()
        runMainUntil { export.isCompleted }
        // Transformer's own cancel runs on the main thread.
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("${output.length()} bytes are left", output.exists())
    }

    /** Exported anyway with every sound missing: there is nothing left to build a file of. */
    @Test
    fun withEverySoundMissingItFailsAsMissingMedia() {
        val failure = failureOf(project(clip(ClipType.Audio)))
        assertEquals(ExportFailure.MissingMedia, (failure as? ExportFailedException)?.failure)
    }

    /**
     * A hidden video that plays its sound is not steadied and gets no masks. The masks would
     * throw the segmenter's missing native library, the analysis would fail on the media.
     */
    @Test
    fun nothingIsMadeForAPictureNobodySees() {
        val video = clip(ClipType.Video).copy(stabilize = Stabilization(), cutout = Cutout())
        val failure = failureOf(project(video, hidden = true))
        assertEquals(ExportFailure.MissingMedia, (failure as? ExportFailedException)?.failure)
        assertTrue("${stabilizer.failed.value}", stabilizer.failed.value.isEmpty())
    }

    private companion object {
        const val RATE = 48_000
        const val TIMEOUT_NS = 60_000_000_000L
    }
}
