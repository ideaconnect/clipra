package tech.idct.clipra.core.engine.export

import android.media.MediaCodec
import android.media.metrics.LogSessionId
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Muxer
import androidx.media3.muxer.MuxerException
import androidx.media3.muxer.SeekableMuxerOutput
import androidx.media3.muxer.WavMuxer
import androidx.media3.transformer.Codec
import com.google.common.collect.ImmutableList
import tech.idct.clipra.core.engine.render.PauseGate
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The encoder of a sound file (#523): none. Android has no encoder for PCM, and Transformer only
 * writes what an encoder gives it, so [PcmEncoder] stands in for one and hands the mix on as it
 * is, resampled by Media3 to [sampleRate].
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
internal class PcmEncoderFactory(private val sampleRate: Int) : Codec.EncoderFactory {
    /**
     * [format] is the mix's, and has no MIME type: Media3 looks for a phone's encoder first and
     * finds none.
     */
    override fun createForAudioEncoding(format: Format, logSessionId: LogSessionId?): Codec =
        PcmEncoder(
            format.buildUpon()
                .setSampleMimeType(MimeTypes.AUDIO_RAW)
                .setSampleRate(sampleRate)
                .build(),
        )

    override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec =
        throw UnsupportedOperationException("A sound file has no picture")

    override fun audioNeedsEncoding(): Boolean = true
}

/**
 * Gives back each buffer of PCM it was given. The rate of [format] is the one Media3 resamples
 * the mix to.
 */
@OptIn(UnstableApi::class)
private class PcmEncoder(private val format: Format) : Codec {
    private val buffer = ByteBuffer.allocateDirect(BUFFER_BYTES).order(ByteOrder.nativeOrder())
    private val info = MediaCodec.BufferInfo()

    /** [buffer] holds samples the muxer hasn't taken yet. */
    private var filled = false
    private var inputEnded = false

    override fun getConfigurationFormat(): Format = format

    override fun getName(): String = "clipra.pcm"

    override fun getInputSurface(): Surface = throw UnsupportedOperationException()

    override fun maybeDequeueInputBuffer(inputBuffer: DecoderInputBuffer): Boolean {
        if (filled || inputEnded) return false
        buffer.clear()
        inputBuffer.data = buffer
        return true
    }

    override fun queueInputBuffer(inputBuffer: DecoderInputBuffer) {
        filled = inputBuffer.data?.hasRemaining() == true
        info.set(0, buffer.remaining(), inputBuffer.timeUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
        if (inputBuffer.isEndOfStream) inputEnded = true
        inputBuffer.data = null
    }

    override fun signalEndOfInputStream(): Unit = throw UnsupportedOperationException()

    override fun getInputFormat(): Format = format

    override fun getOutputFormat(): Format = format

    override fun getOutputBuffer(): ByteBuffer? = buffer.takeIf { filled }

    override fun getOutputBufferInfo(): MediaCodec.BufferInfo? = info.takeIf { filled }

    override fun releaseOutputBuffer(render: Boolean) {
        filled = false
    }

    override fun releaseOutputBuffer(renderPresentationTimeUs: Long) = releaseOutputBuffer(false)

    override fun isEnded(): Boolean = inputEnded && !filled

    override fun release() = Unit

    private companion object {
        /** About a third of a second at 48 kHz. */
        const val BUFFER_BYTES = 64 * 1024
    }
}

/**
 * Writes the samples of [PcmEncoder] to a WAV file (#523). Without a picture no compositor runs,
 * so what a video export has from it is here: a pause waits at [gate] before the next samples are
 * written, and [writtenUs] says how far the file is.
 */
@OptIn(UnstableApi::class)
internal class WavMuxerFactory(private val gate: PauseGate) : Muxer.Factory {
    /** The time of the last samples written. */
    @Volatile
    var writtenUs: Long = 0
        private set

    override fun create(path: String): Muxer {
        val output = try {
            SeekableMuxerOutput.of(path)
        } catch (e: IOException) {
            throw MuxerException("Couldn't open the sound file", e)
        }
        return Gated(WavMuxer(output))
    }

    override fun getSupportedSampleMimeTypes(trackType: @C.TrackType Int): ImmutableList<String> =
        if (trackType == C.TRACK_TYPE_AUDIO) {
            ImmutableList.of(MimeTypes.AUDIO_RAW)
        } else {
            ImmutableList.of()
        }

    private inner class Gated(private val wav: WavMuxer) : Muxer by wav {
        override fun writeSampleData(trackId: Int, data: ByteBuffer, bufferInfo: BufferInfo) {
            gate.awaitOpen()
            wav.writeSampleData(trackId, data, bufferInfo)
            writtenUs = bufferInfo.presentationTimeUs
        }

        /**
         * Nothing of the clips' goes into the file, as in a video export (#219): Transformer
         * hands over the first clip's, which can say where it was recorded. [WavMuxer] itself
         * throws on any.
         */
        override fun addMetadataEntry(metadataEntry: Metadata.Entry) = Unit
    }
}
