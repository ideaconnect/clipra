package tech.idct.clipra.core.engine.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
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

/**
 * The export's steps that work clip by clip without a stop check of their own (#323): the
 * reversed sounds and the speech finding ask the export's stop check before each clip, so a
 * pause holds them there and a cancel stops them after the clip they are on.
 *
 * Robolectric decodes no sound, so nothing is made here; the checks the steps ask are counted.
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
}
