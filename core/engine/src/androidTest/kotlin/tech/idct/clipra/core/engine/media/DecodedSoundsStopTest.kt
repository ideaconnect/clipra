package tech.idct.clipra.core.engine.media

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A sound copy (#268) that is stopped while it is decoded, as a cancelled export stops it
 * (#287), ends at once and leaves no file. [DecodedSounds.prepare] makes a copy on every
 * Android version when asked, so unlike `DecodedSoundsTest` its test runs from Android 12 on
 * too; the export's own call makes none there.
 */
@RunWith(AndroidJUnit4::class)
class DecodedSoundsStopTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val root = File(context.cacheDir, "decoded-sounds-stop-test").apply {
        deleteRecursively()
        mkdirs()
    }
    private val cache = MediaCache(File(root, "cache"))

    @Test
    fun aCopyStoppedWhileItIsDecodedLeavesNoFile() {
        val sound = asset("golden/minute.m4a")
        val copy = cache.decodedSound(sound.id)
        val part = File(copy.path + ".part")
        val decoding = AtomicBoolean(false)

        val stoppedAt = SystemClock.elapsedRealtime()
        // Stopped once the decoder has written sound to the copy: in the middle of the decode.
        val made = DecodedSounds(context, cache).prepare(sound) {
            (part.length() > 0).also { if (it) decoding.set(true) }
        }
        val stoppedMs = SystemClock.elapsedRealtime() - stoppedAt

        assertFalse(made)
        assertTrue("the decode wrote no sound before the stop", decoding.get())
        for (file in listOf(copy, part, File(copy.path + ".none"))) {
            assertFalse(file.name, file.exists())
        }

        // Not stopped, the same media is copied whole: the stop, not the media, ended it.
        val wholeAt = SystemClock.elapsedRealtime()
        assertTrue(DecodedSounds(context, cache).prepare(sound))
        val wholeMs = SystemClock.elapsedRealtime() - wholeAt
        Log.i(TAG, "stopped after $stoppedMs ms, the whole copy took $wholeMs ms")
        assertTrue(copy.exists())
        assertTrue("stopped after $stoppedMs ms, whole in $wholeMs ms", stoppedMs < wholeMs)
    }

    /**
     * The export's own call, as its render makes it: a cancel of the export stops the copy it is
     * making. Android 12 and later make no copies there.
     */
    @Test
    fun aCancelledExportStopsTheCopyItIsMaking() = runBlocking {
        assumeTrue("Android 12 and later make no copies", DecodedSounds.NEEDED)
        val sound = asset("golden/minute.m4a")
        val clip = Clip("clip", ClipType.Audio, 0, 3_000_000, MediaRef(sound.id, 0, 3_000_000))
        val project = Project(
            id = "stop",
            name = "Stop",
            media = listOf(sound),
            layers = listOf(Layer("L1", clips = listOf(clip))),
        )
        val copy = cache.decodedSound(sound.id)
        val part = File(copy.path + ".part")

        val export = launch(Dispatchers.IO) { DecodedSounds(context, cache).prepareAll(project) }
        while (part.length() == 0L && export.isActive) delay(5)
        assertTrue("the copy ended before it wrote any sound", export.isActive)
        val cancelledAt = SystemClock.elapsedRealtime()
        export.cancelAndJoin()
        val tailMs = SystemClock.elapsedRealtime() - cancelledAt

        Log.i(TAG, "the export's copy ended $tailMs ms after the cancel")
        for (file in listOf(copy, part, File(copy.path + ".none"))) {
            assertFalse(file.name, file.exists())
        }
    }

    private fun asset(path: String): MediaAsset {
        val file = File(root, path.substringAfterLast('/'))
        instrumentation.context.assets.open(path).use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return MediaInspector.inspect(context, Uri.fromFile(file))
    }

    private companion object {
        const val TAG = "DecodedSoundsStopTest"
    }
}
