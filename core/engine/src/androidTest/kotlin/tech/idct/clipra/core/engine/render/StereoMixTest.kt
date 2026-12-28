package tech.idct.clipra.core.engine.render

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.CompositionPlayer
import androidx.media3.transformer.Effects
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.idct.clipra.core.engine.export.ExportRenderer
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.ProjectMediaResolver
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.core.model.export.ExportSettings
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The mix is in stereo whatever sound comes first (#523). Media3 mixes in the format of the first
 * sound of the lowest layer that plays, so a mono voice there made a whole video mono, its music
 * included.
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
@RunWith(AndroidJUnit4::class)
class StereoMixTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val root = File(context.cacheDir, "stereo-mix-test").apply { deleteRecursively() }
    private val cache = MediaCache(File(root, "cache"))
    private val tones = TestTones(context, root)

    @Test
    fun aMonoVoiceLeavesTheMusicInStereoInAVideo() = runBlocking {
        val rendered = ExportRenderer(context, cache).render(
            tones.voiceThenMusicUnderACard(),
            ExportSettings(resolution = Resolution.HD),
            PauseGate(),
        ) {}
        val heard = HeardSound.decoded(context, rendered.file)
        rendered.file.delete()
        heard.assertVoiceThenMusicInStereo("video")
    }

    /** The preview plays the same sequences, through `CompositionPlayer`. */
    @Test
    fun aMonoVoiceLeavesTheMusicInStereoInThePreview() {
        val timeline = ProjectRender.timeline(
            tones.voiceThenMusicUnderACard(),
            ProjectMediaResolver(context, cache, forExport = false, maxImageSide = 64),
            64,
            64,
        )
        // The first sequence is the picture's canvas.
        val sounds = CompositionFactory.create(context, timeline).sequences.drop(1)
        played(Composition.Builder(sounds)).assertVoiceThenMusicInStereo("preview")
    }

    /** What `CompositionPlayer` mixes of [composition] as it plays it, silently. */
    private fun played(composition: Composition.Builder): HeardSound {
        val tap = MixTap()
        val done = CountDownLatch(1)
        val error = AtomicReference<PlaybackException?>()
        lateinit var player: CompositionPlayer
        instrumentation.runOnMainSync {
            player = CompositionPlayer.Builder(context).build()
            player.volume = 0f
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) done.countDown()
                }

                override fun onPlayerError(playbackError: PlaybackException) {
                    error.set(playbackError)
                    done.countDown()
                }
            })
            player.setComposition(
                composition.setEffects(Effects(listOf(tap), emptyList())).build(),
            )
            player.prepare()
            player.play()
        }
        val ended = done.await(1, TimeUnit.MINUTES)
        instrumentation.runOnMainSync { player.release() }
        error.get()?.let { throw it }
        assertTrue("the preview timed out", ended)
        return tap.heard()
    }

    /** Keeps the samples that pass it, after the mix. */
    private class MixTap : BaseAudioProcessor() {
        private var format = AudioFormat.NOT_SET
        private val chunks = mutableListOf<ShortArray>()

        override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
            format = inputAudioFormat
            return inputAudioFormat
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val input = inputBuffer.duplicate().order(ByteOrder.nativeOrder())
            val chunk = if (format.encoding == C.ENCODING_PCM_FLOAT) {
                val floats = input.asFloatBuffer()
                ShortArray(floats.remaining()) { (floats.get() * 32767).toInt().toShort() }
            } else {
                val shorts = input.asShortBuffer()
                ShortArray(shorts.remaining()).also { shorts.get(it) }
            }
            synchronized(chunks) { chunks += chunk }
            replaceOutputBuffer(inputBuffer.remaining()).put(inputBuffer).flip()
        }

        fun heard() = synchronized(chunks) {
            HeardSound(format.sampleRate, format.channelCount, HeardSound.joined(chunks))
        }
    }
}
