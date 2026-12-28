package tech.idct.clipra.core.engine.render

import android.content.Context
import android.graphics.Color
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EditedMediaItem
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.collect.ImmutableList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaExtractor
import org.robolectric.shadows.util.DataSource
import tech.idct.clipra.core.model.AudioSettings
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The sound of a composition (#523): in stereo whatever the clips are, and alone when asked. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SoundCompositionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var file: File

    @Before
    fun aSoundOfTwoSeconds() {
        file = folder.newFile("voice.m4a")
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 1)
        format.setLong(MediaFormat.KEY_DURATION, 2_000_000)
        ShadowMediaExtractor.addTrack(DataSource.toDataSource(file.path), format, ByteArray(8))
    }

    private fun clip(audio: AudioSettings = AudioSettings()) =
        RenderClip("voice", 0, 2_000_000, RenderSource.Audio(file.path), audio = audio)

    private fun timeline(vararg layers: RenderLayer) = RenderTimeline(
        width = 320,
        height = 240,
        frameRate = 30,
        durationUs = 2_000_000,
        background = Color.BLACK,
        layers = layers.toList(),
    )

    /** What [item] makes of one frame of [channels] samples, all [value]. */
    private fun heard(item: EditedMediaItem, channels: Int, value: Short): List<Short> =
        heard(item, List(channels) { value })

    /** What [item] makes of one [frame] of samples, one for each channel. */
    private fun heard(item: EditedMediaItem, frame: List<Short>): List<Short> {
        val channels = frame.size
        val pipeline = AudioProcessingPipeline(ImmutableList.copyOf(item.effects.audioProcessors))
        val out = pipeline.configure(AudioFormat(48_000, channels, C.ENCODING_PCM_16BIT))
        pipeline.flush(StreamMetadata.DEFAULT)
        assertEquals("$channels channels in", 2, out.channelCount)
        val input = ByteBuffer.allocateDirect(channels * 2).order(ByteOrder.nativeOrder())
        frame.forEach(input::putShort)
        input.flip()
        if (!pipeline.isOperational) return List(2) { input.getShort() }
        pipeline.queueInput(input)
        val result = pipeline.output.order(ByteOrder.nativeOrder())
        return List(result.remaining() / 2) { result.getShort() }
    }

    /** A mono sound first would make Media3 mix everything in mono. */
    @Test
    fun everyClipJoinsTheMixInStereo() {
        val timeline = timeline(RenderLayer(listOf(clip())))
        // The first sequence is the picture's canvas.
        val video = CompositionFactory.create(context, timeline).sequences.drop(1)
        val sound = CompositionFactory.createSound(context, timeline)!!.sequences
        for (sequences in listOf(video, sound)) {
            assertEquals(1, sequences.size)
            val item = sequences.single().editedMediaItems.first()
            assertEquals("mono, as loud", listOf<Short>(800, 800), heard(item, 1, 800))
            assertEquals("stereo", listOf<Short>(800, 800), heard(item, 2, 800))
        }
    }

    /**
     * Each channel of a surround sound is heard on its own side, on none of the other's. Media3's
     * own matrices would play the right front on the left, and have none for 7 and 8 channels.
     */
    @Test
    fun aSurroundSoundKeepsItsSides() {
        val timeline = timeline(RenderLayer(listOf(clip())))
        val item = CompositionFactory.createSound(context, timeline)!!
            .sequences.single().editedMediaItems.first()
        val left = "left"
        val right = "right"
        val both = "both"
        val layouts = listOf(
            listOf(left, right, both),
            listOf(left, right, left, right),
            listOf(left, right, both, left, right),
            listOf(left, right, both, both, left, right),
            listOf(left, right, both, both, left, right, both),
            listOf(left, right, both, both, left, right, left, right),
        )
        for (layout in layouts) {
            val sides = layout.indices.map { channel ->
                val frame = List<Short>(layout.size) { if (it == channel) 1_000 else 0 }
                val (l, r) = heard(item, frame)
                when {
                    l > 0 && r == 0.toShort() -> left
                    r > 0 && l == 0.toShort() -> right
                    l == r && l > 0 -> both
                    else -> "$l, $r"
                }
            }
            assertEquals("${layout.size} channels", layout, sides)
        }
    }

    /** The clip's gain comes after it, on both channels. */
    @Test
    fun aClipsVolumeIsKeptInStereo() {
        val quiet = clip(AudioSettings(volume = 0.5f))
        val composition =
            CompositionFactory.createSound(context, timeline(RenderLayer(listOf(quiet))))!!
        val item = composition.sequences.single().editedMediaItems.first()
        assertEquals(listOf<Short>(400, 400), heard(item, 1, 800))
        assertEquals(listOf<Short>(400, 400), heard(item, 2, 800))
    }

    /**
     * The limiter holds what comes out of the stereo mix, so a surround sound normalized up
     * doesn't clip. Six channels, as mono and stereo come out the same in either order.
     */
    @Test
    fun theLimiterHoldsTheStereoMix() {
        val louder = clip(AudioSettings(loudnessTarget = -14, measuredLufs = -20f))
        val composition =
            CompositionFactory.createSound(context, timeline(RenderLayer(listOf(louder))))!!
        val item = composition.sequences.single().editedMediaItems.first()
        val out = heard(item, 6, 8_000)
        // At the limiter's ceiling, -1.5 dBFS.
        assertTrue("$out", out.all { it in 27_000..27_572 })
    }

    @Test
    fun withoutASoundThereIsNoComposition() {
        assertNull(CompositionFactory.createSound(context, timeline()))
        val muted = RenderLayer(listOf(clip()), muted = true)
        assertNull(CompositionFactory.createSound(context, timeline(muted)))
        val turnedDown = RenderLayer(listOf(clip(AudioSettings(volume = 0f))))
        assertNull(CompositionFactory.createSound(context, timeline(turnedDown)))
    }
}
