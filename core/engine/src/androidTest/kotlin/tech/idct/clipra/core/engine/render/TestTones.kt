package tech.idct.clipra.core.engine.render

import android.content.Context
import android.net.Uri
import android.util.Log
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import tech.idct.clipra.core.engine.media.AudioDecoder
import tech.idct.clipra.core.engine.media.MediaInspector
import tech.idct.clipra.core.engine.media.PcmWav
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.TextSpec
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Sounds whose tones say which one is heard, and on which side (#523): the voice is mono, 440 Hz;
 * the music has 1000 Hz on the left and 2000 Hz on the right. Written into [root].
 */
internal class TestTones(private val context: Context, private val root: File) {
    val voice: MediaAsset by lazy { wav("voice.wav", 1) { VOICE } }
    val music: MediaAsset by lazy { wav("music.wav", 2) { if (it == 0) LEFT else RIGHT } }

    private fun wav(name: String, channels: Int, hz: (channel: Int) -> Int): MediaAsset {
        val frames = RATE * SECONDS
        val data = ByteBuffer.allocate(frames * channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) {
            for (c in 0 until channels) {
                val sample = LEVEL * sin(2 * PI * hz(c) * frame / RATE)
                data.putShort((sample * 32767).toInt().toShort())
            }
        }
        val file = File(root.apply { mkdirs() }, name)
        file.outputStream().use {
            it.write(PcmWav.header(RATE, channels, frames.toLong()))
            it.write(data.array())
        }
        return MediaInspector.inspect(context, Uri.fromFile(file))
    }

    /** A clip that plays [asset] from its start. */
    fun clip(asset: MediaAsset, startUs: Long, lengthUs: Long) = Clip(
        id = "clip-${asset.id}",
        type = if (asset.kind == MediaKind.Audio) ClipType.Audio else ClipType.Video,
        startUs = startUs,
        durationUs = lengthUs,
        source = MediaRef(asset.id, 0, lengthUs),
    )

    fun project(media: List<MediaAsset>, vararg layers: Layer) =
        Project(id = "tones", name = "Test tones", media = media, layers = layers.toList())

    /**
     * The voice for two seconds from the start of the lowest layer, then the music for two on the
     * layer above it. Media3 takes the mix's format from that first sound.
     */
    fun voiceThenMusic(): Project = project(
        listOf(voice, music),
        Layer("L1", clips = listOf(clip(voice, 0, 2 * SEC))),
        Layer("L2", clips = listOf(clip(music, 2 * SEC, 2 * SEC))),
    )

    /** [voiceThenMusic] with a text card on top, so that there is something to see. */
    fun voiceThenMusicUnderACard(): Project = voiceThenMusic().let {
        val card = Clip("card", ClipType.TextCard, 0, 4 * SEC, text = TextSpec("Lisbon"))
        it.copy(layers = it.layers + Layer("L3", clips = listOf(card)))
    }

    companion object {
        const val SEC = 1_000_000L
        const val VOICE = 440
        const val LEFT = 1_000
        const val RIGHT = 2_000

        /** Each tone's peak, as a share of full scale. */
        const val LEVEL = 0.25

        /** How long each sound is. */
        const val SECONDS = 6
        private const val RATE = 48_000
    }
}

/** What came out of an export or the preview: interleaved 16-bit samples. */
internal class HeardSound(val rate: Int, val channels: Int, private val samples: ShortArray) {
    val seconds: Double get() = samples.size.toDouble() / channels / rate

    /** How loud the tone [hz] is on [channel] between two times, as a share of full scale. */
    fun level(hz: Int, channel: Int, from: Double, to: Double): Double {
        var sine = 0.0
        var cosine = 0.0
        val first = (from * rate).toInt()
        val last = (to * rate).toInt()
        for (i in first until last) {
            val value = samples[i * channels + channel] / 32768.0
            sine += value * sin(2 * PI * hz * i / rate)
            cosine += value * cos(2 * PI * hz * i / rate)
        }
        return 2 * hypot(sine, cosine) / (last - first)
    }

    /** The largest sample of any channel between two times. */
    fun peak(from: Double, to: Double): Int =
        ((from * rate).toInt() * channels until (to * rate).toInt() * channels)
            .maxOf { abs(samples[it].toInt()) }

    /**
     * Holds this to be [TestTones.voiceThenMusic]: the voice on both sides, as loud as it is, and
     * after it each of the music's tones on its own side only.
     */
    fun assertVoiceThenMusicInStereo(label: String) {
        assertEquals("$label: channels", 2, channels)
        for ((side, own, other) in listOf(
            Triple(0, TestTones.LEFT, TestTones.RIGHT),
            Triple(1, TestTones.RIGHT, TestTones.LEFT),
        )) {
            val voice = level(TestTones.VOICE, side, 0.5, 1.5)
            val music = level(own, side, 2.5, 3.5)
            val leaked = level(other, side, 2.5, 3.5)
            Log.i("TestTones", "$label, side $side: voice $voice, own tone $music, other $leaked")
            assertEquals("$label: voice on side $side", TestTones.LEVEL, voice, 0.02)
            assertEquals("$label: music on side $side", TestTones.LEVEL, music, 0.02)
            assertTrue("$label: the other side's tone on side $side: $leaked", leaked < 0.005)
        }
    }

    companion object {
        /** The sound track of [file], decoded. */
        fun decoded(context: Context, file: File): HeardSound {
            val chunks = mutableListOf<ShortArray>()
            val format = AudioDecoder.decode(context, file.path) { samples, count, _, _ ->
                chunks += samples.copyOf(count)
            }!!
            return HeardSound(format.sampleRate, format.channels, joined(chunks))
        }

        /** The samples of a 16-bit WAV file, read as they are written. */
        fun wav(bytes: ByteArray): HeardSound {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("RIFF", String(bytes, 0, 4))
            assertEquals("PCM, 16 bit", 1 to 16, b.getShort(20).toInt() to b.getShort(34).toInt())
            assertEquals("the samples fill the file", bytes.size - 44, b.getInt(40))
            val samples = ShortArray((bytes.size - 44) / 2) { b.getShort(44 + it * 2) }
            return HeardSound(b.getInt(24), b.getShort(22).toInt(), samples)
        }

        fun joined(chunks: List<ShortArray>): ShortArray {
            val all = ShortArray(chunks.sumOf { it.size })
            var at = 0
            for (chunk in chunks) {
                chunk.copyInto(all, at)
                at += chunk.size
            }
            return all
        }
    }
}
