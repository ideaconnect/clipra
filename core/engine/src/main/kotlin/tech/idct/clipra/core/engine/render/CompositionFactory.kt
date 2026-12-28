package tech.idct.clipra.core.engine.render

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaFormat
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.SpeedParameters
import androidx.media3.common.audio.ChannelMixingAudioProcessor
import androidx.media3.common.audio.ChannelMixingMatrix
import androidx.media3.common.audio.SpeedProvider
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import tech.idct.clipra.core.model.SpeedCurve
import tech.idct.clipra.core.model.normalizeDb
import java.io.File

/**
 * Turns a [RenderTimeline] into a Media3 [Composition] for Transformer (export) and
 * CompositionPlayer (preview).
 *
 * Video: one sequence holding a blank canvas as long as the timeline, at the timeline's frame
 * rate; the [LayerCompositor] effect draws every layer onto it. The export's canvas is an image.
 * The preview's is a [CanvasClips] clip, repeated, since CompositionPlayer plays images at 30
 * frames a second (#227). Audio: one audio-only sequence per layer that has video clips, with
 * gaps where the layer is silent; Media3 mixes the sequences.
 */
@OptIn(UnstableApi::class, ExperimentalApi::class)
object CompositionFactory {
    /** [canvas]: the preview's canvas clip at the timeline's frame rate; null for the image. */
    fun create(
        context: Context,
        timeline: RenderTimeline,
        includeAudio: Boolean = true,
        gate: PauseGate? = null,
        live: LiveEdits? = null,
        canvas: CanvasClips.Clip? = null,
        listener: LayerCompositor.Listener? = null,
    ): Composition {
        // One compositor for every canvas item: an item with the same effects keeps Media3's
        // effect pipeline, and so the compositor's decoders, as it is.
        val effects = Effects(emptyList(), listOf(LayerCompositor(timeline, listener, gate, live)))
        val video = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
        if (canvas == null) {
            val image = MediaItem.Builder()
                .setUri(Uri.fromFile(canvasImage(context)))
                .setImageDurationMs(timeline.durationUs / 1_000)
                .build()
            video.addItem(
                EditedMediaItem.Builder(image)
                    .setFrameRate(timeline.frameRate)
                    .setDurationUs(timeline.durationUs)
                    .setEffects(effects)
                    .build(),
            )
        } else {
            addCanvasClips(video, canvas, timeline.durationUs, effects)
        }
        val sequences = buildList {
            add(video.build())
            if (includeAudio) {
                addAll(audioSequences(context, timeline))
            }
        }
        return Composition.Builder(sequences).build()
    }

    /**
     * Only the sound of [timeline], for the export of a project without a picture (#523): the
     * sequences [create] adds to the canvas. Null when no clip of it plays, as when all their
     * media is missing: Media3 has nothing to build a file of then.
     */
    fun createSound(context: Context, timeline: RenderTimeline): Composition? =
        audioSequences(context, timeline).takeIf { it.isNotEmpty() }
            ?.let { Composition.Builder(it).build() }

    private fun audioSequences(
        context: Context,
        timeline: RenderTimeline,
    ): List<EditedMediaItemSequence> =
        timeline.layers.mapNotNull { audioSequence(context, it, timeline.durationUs) }

    /**
     * [canvas] repeated to [durationUs], the last one clipped. Its frames set the preview's
     * rate; the item's frame rate stays unset, since Media3 would drop frames that come a
     * microsecond early by it.
     */
    private fun addCanvasClips(
        sequence: EditedMediaItemSequence.Builder,
        canvas: CanvasClips.Clip,
        durationUs: Long,
        effects: Effects,
    ) {
        var atUs = 0L
        while (atUs < durationUs) {
            val lengthUs = minOf(canvas.durationUs, durationUs - atUs)
            val item = MediaItem.Builder().setUri(Uri.fromFile(canvas.file))
            if (lengthUs < canvas.durationUs) {
                item.setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder().setEndPositionUs(lengthUs).build(),
                )
            }
            // CompositionPlayer needs every item's duration: the file's, before clipping.
            sequence.addItem(
                EditedMediaItem.Builder(item.build())
                    .setDurationUs(canvas.durationUs)
                    .setEffects(effects)
                    .build(),
            )
            atUs += lengthUs
        }
    }

    private fun audioSequence(
        context: Context,
        layer: RenderLayer,
        durationUs: Long,
    ): EditedMediaItemSequence? {
        if (layer.muted) return null
        // A held frame (rate 0) is silent; other speeds and ramps play their sound at the
        // clip's speed with its pitch kept, a reversed clip back to front once that sound is
        // made (#22). Clips turned all the way down (such as a video whose sound was
        // extracted) add nothing.
        val clips = layer.clips.filter {
            it.soundSource() != null && it.audio.volume > 0f &&
                (it.speed.rate > 0 || it.speed.ramp != null)
        }.sortedBy { it.startUs }
        if (clips.isEmpty()) return null
        val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
        var position = 0L
        for (clip in clips) {
            val (path, inPointUs) = clip.soundSource()!!
            if (clip.startUs > position) sequence.addGap(clip.startUs - position)
            // Clips that overlap for a transition: the incoming clip's sound starts where the
            // outgoing clip ends.
            val start = maxOf(clip.startUs, position)
            if (start >= clip.endUs) continue
            // A reversed sound starts at the clip's last moment, so it plays forwards too.
            val skipUs = clip.playedOffsetAt(start)
            // A sound can end before the clip's media does: a cleaned voice covers only the
            // sound track, which may stop short of the picture. Media3 refuses a clip past the
            // file's end, so it plays to its end and the next gap keeps later clips in time.
            val fileUs = fileDurationUs(context, path)
            val mediaEndUs = inPointUs + clip.sourceSpanUs
            val endUs = minOf(mediaEndUs, fileUs)
            if (inPointUs + skipUs >= endUs) continue
            val item = MediaItem.Builder()
                .setUri(MediaSources.uri(path))
                .setClippingConfiguration(
                    MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionUs(inPointUs + skipUs)
                        .setEndPositionUs(endUs)
                        .build(),
                )
                .build()
            // CompositionPlayer needs every item's duration: the file's, before clipping.
            val gain = ClipGain(
                volume = clip.audio.volume,
                fadeInUs = clip.audio.fadeInUs,
                fadeOutUs = clip.audio.fadeOutUs,
                durationUs = clip.durationUs,
                offsetUs = start - clip.startUs,
                normalizeDb = clip.audio.normalizeDb,
                ducks = clip.ducks,
            )
            val edited = EditedMediaItem.Builder(item)
                .setRemoveVideo(true)
                .setDurationUs(fileUs)
                // In stereo before the gain, whose limiter then holds what is heard.
                .setEffects(Effects(listOf(toStereo(), gain), emptyList()))
            if (clip.speed.ramp != null || clip.speed.rate != 1.0) {
                edited.setSpeed(SpeedParameters(ClipSpeed(clip, skipUs), true))
            }
            sequence.addItem(edited.build())
            position = if (endUs < mediaEndUs) {
                clip.startUs +
                    SpeedCurve.timelineOffset(clip.speed, clip.sourceSpanUs, endUs - inPointUs)
            } else {
                clip.endUs
            }
        }
        if (position < durationUs) sequence.addGap(durationUs - position)
        return sequence.build()
    }

    /**
     * Every clip's sound joins the mix in stereo (#523). Media3 mixes in the format of the first
     * sound of the lowest layer that plays, so a mono one there, such as a voiceover or a cleaned
     * voice, made the whole mix mono, music included. It has matrices for 1 to 6 channels.
     */
    private fun toStereo() = ChannelMixingAudioProcessor().apply {
        for (channels in 1..2) {
            putChannelMixingMatrix(ChannelMixingMatrix.createForConstantGain(channels, 2))
        }
        for (channels in 3..6) {
            putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(channels, 2))
        }
    }

    private fun RenderClip.soundSource(): Pair<String, Long>? {
        // A reversed clip (#22) plays its own back-to-front file, from its start.
        if (speed.reverse) return reversedSoundPath?.let { it to 0L }
        // A cleaned voice (#38, #39), else the sound decoded to PCM below Android 12 (#268), else
        // the media's own sound; all three are lined up with the media from its start.
        return when (val source = source) {
            is RenderSource.Video ->
                if (source.hasAudio) {
                    (voicePath ?: decodedSoundPath ?: source.path) to source.inPointUs
                } else {
                    null
                }

            is RenderSource.Audio ->
                (voicePath ?: decodedSoundPath ?: source.path) to source.inPointUs

            is RenderSource.Image, is RenderSource.Drawn, RenderSource.Adjustment -> null
        }
    }

    private fun fileDurationUs(context: Context, path: String): Long {
        val extractor = MediaSources.open(context, path)
        try {
            return (0 until extractor.trackCount).maxOf {
                val format = extractor.getTrackFormat(it)
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION)
                } else {
                    0L
                }
            }
        } finally {
            extractor.release()
        }
    }

    /** A tiny black PNG: the compositor replaces its pixels, so only its timing matters. */
    private fun canvasImage(context: Context): File {
        val file = File(context.cacheDir, "clipra-canvas.png")
        if (!file.exists()) {
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLACK)
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        return file
    }
}

/**
 * A clip's speed (#22) for Media3, in the media time of its clipped item, which starts [skipUs]
 * into the clip's media.
 */
@OptIn(UnstableApi::class)
private class ClipSpeed(private val clip: RenderClip, private val skipUs: Long) : SpeedProvider {
    override fun getSpeed(timeUs: Long): Float =
        SpeedCurve.mediaSpeedAt(clip.speed, clip.sourceSpanUs, skipUs + timeUs).toFloat()

    override fun getNextSpeedChangeTimeUs(timeUs: Long): Long =
        SpeedCurve.nextSpeedChangeUs(clip.speed, clip.sourceSpanUs, skipUs + timeUs)
            ?.let { it - skipUs }
            ?: C.TIME_UNSET
}
