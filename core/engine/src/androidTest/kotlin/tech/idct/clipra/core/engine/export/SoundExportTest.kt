package tech.idct.clipra.core.engine.export

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.MediaInspector
import tech.idct.clipra.core.engine.media.Stabilizer
import tech.idct.clipra.core.engine.media.VoiceCleaner
import tech.idct.clipra.core.engine.render.HeardSound
import tech.idct.clipra.core.engine.render.PauseGate
import tech.idct.clipra.core.engine.render.TestTones
import tech.idct.clipra.core.engine.render.TestTones.Companion.SEC
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.edit.DeleteClip
import tech.idct.clipra.core.model.edit.ExtractAudio
import tech.idct.clipra.core.model.edit.UnlinkClip
import tech.idct.clipra.core.model.export.ExportSettings
import tech.idct.clipra.core.models.ModelStore
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A project that is only sound, exported on a device (#523): Transformer writes its mix into a WAV
 * file, which lands in Music/Clipra; it starts and ends with the project, a pause holds it, and a
 * cancel or a failure leaves nothing.
 */
@RunWith(AndroidJUnit4::class)
class SoundExportTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val root = File(context.cacheDir, "sound-export-test").apply { deleteRecursively() }
    private val cache = MediaCache(File(root, "cache"))
    private val renderer = ExportRenderer(context, cache)
    private val tones = TestTones(context, root)

    /** Where the tests' own projects render to; a file left there would pass for theirs. */
    private val file = File(context.cacheDir, "exports/tones.wav").apply { delete() }

    /** The exports' own scope: a render that hangs fails its test and doesn't hold it. */
    private val exports = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        exports.cancel()
        root.deleteRecursively()
    }

    /** A video of the repo with a stereo AAC track, as a phone records it. */
    private fun video(): MediaAsset {
        val file = File(root.apply { mkdirs() }, "gray.mp4")
        instrumentation.context.assets.open("spike/gray.mp4").use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return MediaInspector.inspect(context, Uri.fromFile(file))
    }

    /** The name, folder and type MediaStore keeps for [uri]. */
    private fun row(uri: Uri): Triple<String, String, String> = context.contentResolver.query(
        uri,
        arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.MIME_TYPE,
        ),
        null,
        null,
        null,
    )!!.use {
        assertTrue(it.moveToFirst())
        Triple(it.getString(0), it.getString(1), it.getString(2))
    }

    /** The issue's own way there: import a video, detach its sound, unlink them, remove it. */
    @Test
    fun aDetachedSoundAloneIsAWavInMusic() = runBlocking {
        val video = video()
        val clip = tones.clip(video, 0, 4 * SEC)
        val imported = tones.project(listOf(video), Layer("L1", clips = listOf(clip)))
        val alone = listOf(ExtractAudio(clip.id), UnlinkClip(clip.id), DeleteClip(clip.id))
            .fold(imported) { project, command -> command.apply(project) }
        val manager = ExportManager(
            context,
            cache,
            VoiceCleaner(context, cache, ModelStore(File(root, "models"))),
            Cutouts(context, cache),
            Stabilizer(context, cache),
        )
        for (rate in listOf(48_000, 44_100)) {
            withContext(Dispatchers.Main) { manager.start(alone, ExportSettings(soundRate = rate)) }
            val end = withTimeout(TIMEOUT_MS) { manager.state.first { it !is ExportState.Running } }
            assertTrue("$end", end is ExportState.Done)
            val done = end as ExportState.Done
            val uri = Uri.parse(done.uri)
            try {
                val (name, folder, type) = row(uri)
                assertTrue(name, name.matches(Regex("test-tones( \\(\\d+\\))?\\.wav")))
                assertEquals(name, done.fileName)
                assertEquals("Music/Clipra/", folder)
                assertEquals("audio/x-wav", type)
                val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                assertEquals(done.sizeBytes, bytes.size.toLong())
                val heard = HeardSound.wav(bytes)
                Log.i(
                    TAG,
                    "$name in $folder as $type: ${heard.rate} Hz, ${heard.channels} channels, " +
                        "${heard.seconds} s of a 4 s project, ${bytes.size} bytes",
                )
                assertEquals(rate, heard.rate)
                assertEquals(2, heard.channels)
                assertEquals(4.0, heard.seconds, 0.02)
                assertTrue("silent", heard.peak(1.0, 3.0) > 100)
                // The size the Export screen shows.
                val estimate = done.settings.estimatedSoundMegabytes(alone.durationUs) * 1_000_000
                assertEquals(1.0, bytes.size / estimate, 0.01)
            } finally {
                context.contentResolver.delete(uri, null, null)
            }
            assertFalse("the cache file is left", file.exists())
            manager.dismiss()
        }
    }

    @Test
    fun aMonoVoiceLeavesTheMusicInStereo() = runBlocking {
        val rendered = renderer.render(tones.voiceThenMusic(), ExportSettings(), PauseGate()) {}
        val heard = HeardSound.wav(rendered.file.readBytes())
        rendered.file.delete()
        assertEquals(0 to 0, rendered.width to rendered.height)
        heard.assertVoiceThenMusicInStereo("wav")
    }

    @Test
    fun aSoundThatStartsLaterBeginsWithSilence() = runBlocking {
        val music = tones.music
        val later = Layer("L1", clips = listOf(tones.clip(music, SEC, 2 * SEC)))
        val project = tones.project(listOf(music), later)
        val rendered = renderer.render(project, ExportSettings(), PauseGate()) {}
        val heard = HeardSound.wav(rendered.file.readBytes())
        rendered.file.delete()
        Log.i(TAG, "silence up to 0.98 s: peak ${heard.peak(0.0, 0.98)}; ${heard.seconds} s of 3")
        assertEquals(3.0, heard.seconds, 0.02)
        assertEquals("before the sound", 0, heard.peak(0.0, 0.98))
        assertEquals(TestTones.LEVEL, heard.level(TestTones.LEFT, 0, 1.2, 2.8), 0.02)
        assertEquals(TestTones.LEVEL, heard.level(TestTones.RIGHT, 1, 1.2, 2.8), 0.02)
    }

    /**
     * A pause holds the file and the progress, which says how much of the file is there, and the
     * file ends up the same to the byte.
     */
    @Test
    fun aPauseHoldsTheSoundAndChangesNothingOfIt() = runBlocking {
        val project = fiveMinutes()
        renderer.render(project, ExportSettings(), PauseGate()) {}
        val size = file.length()
        val expected = digest(file)
        file.delete()

        val gate = PauseGate()
        val progress = Collections.synchronizedList(mutableListOf<Float>())
        val paused = exports.async {
            renderer.render(project, ExportSettings(), gate) { progress += it }
        }
        closeOnceItWrites(gate)
        val held = file.length()
        val shown = progress.last()
        Thread.sleep(3_000)
        Log.i(TAG, "held at $held of $size bytes, progress $shown")
        assertFalse("it ended", paused.isCompleted)
        assertEquals("written while paused", held, file.length())
        assertEquals("progress while paused", shown, progress.last())
        assertEquals(held.toDouble() / size, shown.toDouble(), 0.01)

        gate.open()
        withTimeout(TIMEOUT_MS) { paused.await() }
        val resumed = file.length() to digest(file)
        file.delete()
        assertEquals(size to expected, resumed)
    }

    /** Nobody opens the gate: the export's own cancel has to, or Transformer's never returns. */
    @Test
    fun aCancelWhilePausedEndsAndLeavesNoFile() = runBlocking {
        val gate = PauseGate()
        val paused = exports.async {
            renderer.render(fiveMinutes(), ExportSettings(), gate) {}
        }
        closeOnceItWrites(gate)

        val started = SystemClock.elapsedRealtime()
        paused.cancel()
        // Transformer's own cancel runs on the main thread, before this does.
        val mainIsFree = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { mainIsFree.countDown() }
        val freed = mainIsFree.await(5, TimeUnit.SECONDS)
        val tookMs = SystemClock.elapsedRealtime() - started
        // Were it held, this lets it go for the tests after this one.
        gate.open()
        assertTrue("the main thread is held", freed)
        withTimeout(TIMEOUT_MS) { paused.join() }
        Log.i(TAG, "cancelled in $tookMs ms, file left: ${file.exists()}")
        assertFalse("a file is left", file.exists())
    }

    /** The music goes while it is exported: what was written by then goes too (#526). */
    @Test
    fun aFailedSoundLeavesNoFile() = runBlocking {
        val gate = PauseGate()
        val export = exports.async {
            runCatching { renderer.render(fiveMinutes(), ExportSettings(), gate) {} }
        }
        closeOnceItWrites(gate)

        assertTrue(File(Uri.parse(tones.music.uri).path!!).delete())
        gate.open()
        val failure = withTimeout(TIMEOUT_MS) { export.await() }.exceptionOrNull()

        assertEquals(ExportFailure.MissingMedia, (failure as? ExportFailedException)?.failure)
        assertFalse("${file.length()} bytes are left", file.exists())
    }

    private fun digest(file: File): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                sha.update(buffer, 0, read)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    /** The music over and over for five minutes, long enough to be paused on its way. */
    private fun fiveMinutes(): Project {
        val clips = List(50) {
            tones.clip(tones.music, it * 6 * SEC, 6 * SEC).copy(id = "clip$it")
        }
        return tones.project(listOf(tones.music), Layer("L1", clips = clips))
    }

    /**
     * Closes [gate] once a part of the file is there, and waits until what was on its way is
     * written and the progress has been told of it.
     */
    private fun closeOnceItWrites(gate: PauseGate) {
        val until = SystemClock.elapsedRealtime() + TIMEOUT_MS
        while (file.length() < 5_000_000 && SystemClock.elapsedRealtime() < until) Thread.sleep(2)
        gate.close()
        assertTrue("it never started", file.length() >= 5_000_000)
        Thread.sleep(1_000)
    }

    private companion object {
        const val TAG = "SoundExport"
        const val TIMEOUT_MS = 120_000L
    }
}
