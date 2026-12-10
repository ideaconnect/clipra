package tech.idct.clipra.core.engine.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.model.AudioSettings
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.models.ModelStore
import kotlin.math.PI
import kotlin.math.sin

/**
 * The export's stop check asked before each unit of work, outside the step's own lock (#323):
 * the reversed sounds and the speech finding ask it before each clip, so a pause holds them
 * there and a cancel stops them after the clip they are on; the sound copies ask it before each
 * media instead, and again at every buffer the decoder gives, inside the copy's own lock.
 *
 * Robolectric decodes no sound, so nothing is made here and no buffer is ever given; the checks
 * the steps ask before their unit of work are counted. The sound copies' test overrides the
 * class's API 34 with API 29: the copies it reaches are made only below Android 12
 * (`DecodedSounds.NEEDED`,
 * `core/engine/src/main/kotlin/tech/idct/clipra/core/engine/media/DecodedSounds.kt:342`).
 *
 * The noise reduction asks inside its own lock, at every block of each of its two passes. Its
 * test puts a recording into the cache, which the noise reduction reads without a decode, so it
 * makes its file here and the checks of both passes are counted.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class PreparationStopChecksTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cache by lazy { MediaCache(folder.newFolder("cache")) }

    private fun sound(id: String) = MediaAsset(
        id = id,
        uri = "file:///nowhere/$id.m4a",
        kind = MediaKind.Audio,
        durationUs = 2_000_000,
        hasAudio = true,
    )

    private fun clip(id: String, speed: Speed = Speed(), audio: AudioSettings = AudioSettings()) =
        Clip(
            id = id,
            type = ClipType.Audio,
            startUs = 0,
            durationUs = 2_000_000,
            source = MediaRef(id, 0, 2_000_000),
            speed = speed,
            audio = audio,
        )

    private fun project(vararg clips: Clip) = Project(
        id = "p",
        name = "Clip by clip",
        media = clips.map { sound(it.id) },
        layers = listOf(Layer("L1", clips = clips.toList())),
    )

    /** Asks counted in [asks]; says stop from ask number [stopAt] on. */
    private class Check(private val stopAt: Int = Int.MAX_VALUE) : () -> Boolean {
        var asks = 0

        override fun invoke(): Boolean = ++asks >= stopAt
    }

    @Test
    fun theReversedSoundsAskBeforeEachClipAndStopWhenTold() {
        val reversed = Speed(reverse = true)
        val project = project(
            clip("a", reversed),
            clip("b", reversed),
            clip("c", reversed),
        )
        val sounds = ReversedSounds(context, cache)

        val goOn = Check()
        sounds.requestAll(project, goOn)
        assertEquals(3, goOn.asks)

        val stop = Check(stopAt = 2)
        sounds.requestAll(project, stop)
        assertEquals("The clips after the stop were asked", 2, stop.asks)
    }

    @Test
    fun theSpeechFindingAsksBeforeEachClipAndStopsWhenTold() {
        val project = project(
            clip("music", audio = AudioSettings(duckUnderSpeech = 12f)),
            clip("voice"),
            clip("talk"),
        )
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder("models")))
        val analyzer = SoundAnalyzer(cache, voices)

        val goOn = Check()
        analyzer.requestSpeech(project, goOn)
        assertEquals(3, goOn.asks)

        val stop = Check(stopAt = 1)
        analyzer.requestSpeech(project, stop)
        assertEquals("The clips after the stop were asked", 1, stop.asks)
    }

    @Test
    @Config(sdk = [29])
    fun theSoundCopiesAskBeforeEachMediaAndStopWhenTold() {
        // "a2" plays the media of "a": the copies are made per media, so it is asked once.
        val project = project(clip("a"), clip("a").copy(id = "a2"), clip("b"), clip("c"))
        val sounds = DecodedSounds(context, cache)

        val goOn = Check()
        runBlocking { sounds.prepareAll(project, goOn) }
        assertEquals(3, goOn.asks)

        val stop = Check(stopAt = 2)
        runBlocking { sounds.prepareAll(project, stop) }
        assertEquals("The media after the stop were asked", 2, stop.asks)
    }

    @Test
    fun theNoiseReductionAsksAtEveryBlockOfBothPasses() {
        val asset = sound("noisy")
        // A recording in the cache already, so nothing is decoded (Robolectric can't).
        val samples = FloatArray(RECORDED_SECONDS * RATE) {
            (0.3 * sin(2 * PI * 440 * it / RATE)).toFloat()
        }
        val recorded = cache.voiceRecorded(asset.id).apply { parentFile?.mkdirs() }
        WavWriter(recorded, RATE).use { it.write(samples, samples.size) }
        val blocks = (samples.size + BLOCK - 1) / BLOCK
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder("models")))

        val goOn = Check()
        assertNotNull(voices.prepare(asset, null, 0.5f, goOn))
        // Once per block in the pass that learns the noise and in the one that gates it.
        assertTrue("${goOn.asks} asks for $blocks blocks", goOn.asks >= 2 * blocks)
    }

    private companion object {
        /** The blocks the noise reduction reads at a time (`VoiceCleaner`'s). */
        const val BLOCK = 8_192

        /** Many blocks in each pass. */
        const val RECORDED_SECONDS = 10

        /** The rate of the cache's recordings, mono. */
        const val RATE = 48_000
    }
}
