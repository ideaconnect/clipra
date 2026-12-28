package tech.idct.clipra.core.engine.export

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4LocationData
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Muxer
import androidx.media3.transformer.Codec
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.engine.render.PauseGate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * The end of a sound export (#523), fed as Transformer feeds it: the stand-in for an encoder hands
 * the mix on as it is, and the muxer writes it, waits while the export is paused and says how far
 * it is. `SoundExportTest` runs it in Transformer on a device.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SoundFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** The mix as Media3 describes it: without a MIME type, at the first sound's rate. */
    private val mix = Format.Builder()
        .setSampleRate(48_000)
        .setChannelCount(2)
        .setPcmEncoding(C.ENCODING_PCM_16BIT)
        .build()

    private val gate = PauseGate()
    private val muxers = WavMuxerFactory(gate)

    /** [count] stereo frames, each sample its own number. */
    private fun samples(count: Int, from: Int = 0): ByteArray =
        ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(count * 2) { putShort((from + it).toShort()) }
        }.array()

    /** Sends [data] through [encoder] into [muxer], as `AudioSampleExporter` does. */
    private fun send(encoder: Codec, muxer: Muxer, track: Int, data: ByteArray, timeUs: Long) {
        val input = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
        assertTrue(encoder.maybeDequeueInputBuffer(input))
        input.data!!.put(data)
        input.flip()
        input.timeUs = timeUs
        encoder.queueInputBuffer(input)
        // Full until its samples are taken.
        assertFalse(encoder.maybeDequeueInputBuffer(input))
        val info = encoder.outputBufferInfo!!
        muxer.writeSampleData(
            track,
            encoder.outputBuffer!!,
            BufferInfo(info.presentationTimeUs, info.size, C.BUFFER_FLAG_KEY_FRAME),
        )
        encoder.releaseOutputBuffer(false)
    }

    @Test
    fun theFileHoldsTheMixAsItWas() {
        val file = File(folder.root, "sound.wav")
        val encoder = PcmEncoderFactory(44_100).createForAudioEncoding(mix, null)
        // Media3 resamples the mix to the encoder's input rate.
        assertEquals(44_100, encoder.inputFormat.sampleRate)
        val written = encoder.outputFormat!!
        assertEquals(MimeTypes.AUDIO_RAW, written.sampleMimeType)
        val muxer = muxers.create(file.path)
        val track = muxer.addTrack(written)

        send(encoder, muxer, track, samples(1_000), 0)
        send(encoder, muxer, track, samples(500, from = 7), 22_675)
        assertEquals(22_675, muxers.writtenUs)
        val end = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
        assertTrue(encoder.maybeDequeueInputBuffer(end))
        end.data!!.flip()
        end.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
        encoder.queueInputBuffer(end)
        assertTrue(encoder.isEnded)
        assertNull(encoder.outputBuffer)
        muxer.close()

        val bytes = file.readBytes()
        val header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(bytes, 0, 4))
        assertEquals("PCM", 1, header.getShort(20).toInt())
        assertEquals("channels", 2, header.getShort(22).toInt())
        assertEquals("rate", 44_100, header.getInt(24))
        assertEquals("bits", 16, header.getShort(34).toInt())
        assertEquals("size", 1_500 * 4, header.getInt(40))
        assertArrayEquals(
            samples(1_000) + samples(500, from = 7),
            bytes.copyOfRange(44, bytes.size),
        )
    }

    /** Transformer hands over the first clip's metadata, with where it was recorded (#219). */
    @Test
    fun nothingOfTheClipsGoesIntoTheFile() {
        val file = File(folder.root, "sound.wav")
        val muxer = muxers.create(file.path)
        val track = muxer.addTrack(mix.buildUpon().setSampleMimeType(MimeTypes.AUDIO_RAW).build())
        muxer.addMetadataEntry(Mp4LocationData(38.7f, -9.1f))
        val data = samples(10)
        muxer.writeSampleData(track, ByteBuffer.wrap(data), BufferInfo(0, data.size, 0))
        muxer.close()
        assertEquals(44L + data.size, file.length())
    }

    @Test
    fun aPauseHoldsTheNextSamplesAndLosesNone() {
        val file = File(folder.root, "sound.wav")
        val muxer = muxers.create(file.path)
        val track = muxer.addTrack(mix.buildUpon().setSampleMimeType(MimeTypes.AUDIO_RAW).build())
        val data = samples(100)
        fun write(timeUs: Long) = muxer.writeSampleData(
            track,
            ByteBuffer.wrap(data),
            BufferInfo(timeUs, data.size, C.BUFFER_FLAG_KEY_FRAME),
        )
        write(1_000)
        gate.close()
        val writer = thread { write(2_000) }
        writer.join(500)
        assertTrue("held", writer.isAlive)
        assertEquals("as far as before the pause", 1_000, muxers.writtenUs)

        gate.open()
        writer.join(5_000)
        assertFalse("still held", writer.isAlive)
        assertEquals(2_000, muxers.writtenUs)
        muxer.close()
        assertEquals(44L + 2 * data.size, file.length())
    }
}
