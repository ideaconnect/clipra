package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import android.graphics.Color
import tech.idct.clipra.core.engine.media.CutoutMasks
import tech.idct.clipra.core.model.Animation
import tech.idct.clipra.core.model.Animations
import tech.idct.clipra.core.model.AudioSettings
import tech.idct.clipra.core.model.BlendMode
import tech.idct.clipra.core.model.CellRect
import tech.idct.clipra.core.model.ColorGrade
import tech.idct.clipra.core.model.CubeLut
import tech.idct.clipra.core.model.Cutout
import tech.idct.clipra.core.model.Easing
import tech.idct.clipra.core.model.Effect
import tech.idct.clipra.core.model.Keyframe
import tech.idct.clipra.core.model.Keyframed
import tech.idct.clipra.core.model.Keyframes
import tech.idct.clipra.core.model.Mask
import tech.idct.clipra.core.model.Size
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.model.SpeedCurve
import tech.idct.clipra.core.model.Stabilized
import tech.idct.clipra.core.model.Transform
import tech.idct.clipra.core.model.Transitions
import tech.idct.clipra.core.model.at
import kotlin.math.roundToLong

/**
 * What the layer compositor draws: the output format and the layers, L1 (bottom) first. Each
 * layer holds clips on the project timeline; times are microseconds. A time without a clip on a
 * layer is a gap, and the layers below show through it.
 */
data class RenderTimeline(
    val width: Int,
    val height: Int,
    val frameRate: Int,
    val durationUs: Long,
    val background: Int,
    val layers: List<RenderLayer>,
    /**
     * The Blur background (#334): the frame and each mosaic cell fill with their lowest video or
     * photo on screen, scaled to cover them and blurred, over [background] and under L1
     * ([BlurredFill]).
     */
    val blurredFill: Boolean = false,
)

/**
 * The video [source] by itself, filling [size] from its start to [endUs]: for pictures of the
 * file, such as its proxy and its stills. Half a frame at [frameRate] is how early the
 * compositor may show a frame.
 */
internal fun videoTimeline(
    source: String,
    size: Size,
    endUs: Long,
    frameRate: Int,
): RenderTimeline {
    val clip = RenderClip(
        id = "video",
        startUs = 0,
        durationUs = endUs,
        source = RenderSource.Video(source, hasAudio = false),
        sourceSpanUs = endUs,
    )
    return RenderTimeline(
        width = size.width,
        height = size.height,
        frameRate = frameRate,
        durationUs = endUs,
        background = Color.BLACK,
        layers = listOf(RenderLayer(clips = listOf(clip))),
    )
}

/**
 * A hidden layer draws nothing; a muted layer adds nothing to the sound. [transitions] join
 * neighbouring clips across their cuts.
 */
data class RenderLayer(
    val clips: List<RenderClip>,
    val hidden: Boolean = false,
    val muted: Boolean = false,
    val transitions: List<RenderTransition> = emptyList(),
) {
    /**
     * What the layer draws at [timeUs], in order: the clips on screen, or, while a transition
     * plays, the transition in place of every piece of its two clips. Each side is its clip's
     * piece for that time: the first before the clip starts, the last once it has ended. No GL:
     * [LayerCompositor] and [BlurredFill] both go by it.
     */
    fun drawnAt(timeUs: Long): List<LayerDraw> {
        fun side(clipId: String): RenderClip? {
            val pieces = clips.filter { it.clipId == clipId }
            return pieces.lastOrNull { it.startUs <= timeUs } ?: pieces.firstOrNull()
        }
        val transition = transitions.firstOrNull { it.isActiveAt(timeUs) }
        val from = transition?.let { side(it.fromClipId) }
        val to = transition?.let { side(it.toClipId) }
        val joined = if (transition != null && from != null && to != null) {
            LayerDraw.Joined(transition, from, to)
        } else {
            null
        }
        var placed = false
        return buildList {
            for (clip in clips) {
                val id = clip.clipId
                if (joined != null && (id == joined.from.clipId || id == joined.to.clipId)) {
                    if (!placed) add(joined)
                    placed = true
                } else if (clip.isActiveAt(timeUs)) {
                    add(LayerDraw.Alone(clip))
                }
            }
        }
    }

    /**
     * The clips that come on screen after [timeUs], at most [aheadUs] later: at their start, or
     * at the start of the transition that brings them in. None on a hidden layer.
     */
    fun comingUp(timeUs: Long, aheadUs: Long): List<RenderClip> {
        if (hidden) return emptyList()
        return clips.filter { clip ->
            val joins = transitions.firstOrNull { it.toClipId == clip.clipId }
            val showsUs = minOf(clip.startUs, joins?.startUs ?: clip.startUs)
            showsUs > timeUs && showsUs <= timeUs + aheadUs
        }
    }
}

/** One thing a layer draws at a time ([RenderLayer.drawnAt]). */
sealed interface LayerDraw {
    data class Alone(val clip: RenderClip) : LayerDraw

    /** [transition] joining its two sides, [from] going out and [to] coming in. */
    data class Joined(val transition: RenderTransition, val from: RenderClip, val to: RenderClip) :
        LayerDraw
}

/**
 * A transition from the project's clip [fromClipId] to [toClipId] over [startUs] to [startUs] +
 * [durationUs]: the outgoing clip plays on past its end and the incoming one starts early.
 * [region] (fractions of the frame, from the top-left) keeps it to part of the frame; null is
 * the whole frame.
 */
data class RenderTransition(
    val fromClipId: String,
    val toClipId: String,
    val startUs: Long,
    val durationUs: Long,
    val type: String,
    val easing: Easing = Easing.EaseInOut,
    val region: Region? = null,
) {
    data class Region(val left: Float, val top: Float, val width: Float, val height: Float)

    fun isActiveAt(timeUs: Long): Boolean = timeUs in startUs until startUs + durationUs

    /** How far along it is at [timeUs], 0 to 1, eased. */
    fun progressAt(timeUs: Long): Float =
        Transitions.ease(easing, (timeUs - startUs).toFloat() / durationUs)
}

/**
 * One clip of a layer. [transform] places it in the frame (see `ClipGeometry`); [fadeInUs]
 * dissolves the clip in over the clip it overlaps on the same layer (a transition across a cut).
 */
data class RenderClip(
    val id: String,
    val startUs: Long,
    val durationUs: Long,
    val source: RenderSource,
    val transform: Transform = Transform(),
    val blend: BlendMode = BlendMode.Normal,
    val opacity: Float = 1f,
    val fadeInUs: Long = 0,
    /**
     * How the clip's media plays (#22): its speed or ramp, forwards or reversed, over
     * [sourceSpanUs] of media from the source's in point (by default what its length plays at a
     * constant speed). Rate 0 holds the first frame (freeze).
     */
    val speed: Speed = Speed(),
    val sourceSpanUs: Long = (durationUs * speed.rate).roundToLong(),
    /** Filters, in order (#25); effects the compositor doesn't draw yet are skipped. */
    val effects: List<Effect> = emptyList(),
    /** Limits one of the effects to a region of the picture (#27). */
    val mask: Mask? = null,
    /** The clip's volume and fades (#36). */
    val audio: AudioSettings = AudioSettings(),
    /**
     * The cleaned voice (#39) to play instead of the source's own sound: mono, 48 kHz and
     * lined up with the source from its start.
     */
    val voicePath: String? = null,
    /**
     * A reversed clip's sound (#22), back to front: the [sourceSpanUs] it plays, from the
     * source's or the cleaned voice's, starting at the clip's last moment.
     */
    val reversedSoundPath: String? = null,
    /**
     * The source's sound decoded to 16-bit PCM WAV below Android 12 (#268), lined up with the
     * source from its start, as the export decodes it. The preview and the export play it in
     * place of the compressed sound, which Media3 would decode on the preview's playback thread
     * there; a cleaned voice still comes first.
     */
    val decodedSoundPath: String? = null,
    /**
     * A reversed clip's picture (#229) laid out back to front: the [sourceSpanUs] it plays, at
     * preview size, its first frame the source's at the out point. The preview plays it
     * forwards; until it is made, and in the export, the source is read back to front.
     */
    val reversedVideoPath: String? = null,
    /** The mosaic cell (#17) the clip is laid out in and cut to; null for the whole frame. */
    val cell: CellRect? = null,
    /** The colour grade (#28), before the filters, and its LUT read from its file. */
    val color: ColorGrade? = null,
    val lut: CubeLut? = null,
    /**
     * The clip's animation in, out and loop (#33), over [clipDurationUs] from
     * [keyframeOriginUs]: the whole clip's, which pieces of it keep. Text animates in its
     * renderer instead.
     */
    val animation: Animation? = null,
    val clipDurationUs: Long = durationUs,
    /** Voices this clip ducks under (#40). */
    val ducks: List<RenderDuck> = emptyList(),
    /** Keyframes (#21) of the transform, the opacity and the mask, in clip time. */
    val transformKeyframes: List<Keyframe<Transform>> = emptyList(),
    val opacityKeyframes: List<Keyframe<Float>> = emptyList(),
    val maskKeyframes: List<Keyframe<Mask>> = emptyList(),
    /** Where clip time starts: the clip's start, kept by the pieces a caption is drawn in. */
    val keyframeOriginUs: Long = startUs,
    /** The cutout (#50, #51): a chroma key, or the person cutout once its masks are made. */
    val cutout: RenderCutout? = null,
    /** Stabilization (#54): each frame's correction by media time, and the clip's zoom. */
    val stabilized: Stabilized? = null,
    /**
     * Whether its picture fills the Blur background (#334): videos and photos do; text, text
     * cards (pictures too), captions, adjustment clips and sound don't.
     */
    val fills: Boolean = false,
    /**
     * The project's clip this is, or is a piece of: a text or a caption renders as several, each
     * with an [id] of its own.
     */
    val clipId: String = id,
) {
    val endUs: Long get() = startUs + durationUs

    /** The transform and opacity of its animation (#33) at [timeUs], over [base]. */
    fun motionAt(timeUs: Long, base: Transform): Animations.Motion =
        Animations.motion(animation, base, timeUs - keyframeOriginUs, clipDurationUs)

    /** The transform at [timeUs] (timeline time), its keyframes applied. */
    fun transformAt(timeUs: Long): Transform =
        Keyframed(transform, transformKeyframes).at(timeUs - keyframeOriginUs, Keyframes::transform)

    /** The opacity at [timeUs] from its keyframes, before any dissolve in. */
    fun keyedOpacityAt(timeUs: Long): Float =
        Keyframed(opacity, opacityKeyframes).at(timeUs - keyframeOriginUs, Keyframes::opacity)

    /** The mask at [timeUs], its keyframes applied. */
    fun maskAt(timeUs: Long): Mask? =
        mask?.let { Keyframed(it, maskKeyframes).at(timeUs - keyframeOriginUs, Keyframes::mask) }

    fun isActiveAt(timeUs: Long): Boolean = timeUs in startUs until endUs

    /** The media offset from the source's in point that plays at [timeUs] (timeline time). */
    fun sourceOffsetAt(timeUs: Long): Long =
        SpeedCurve.sourceOffset(speed, sourceSpanUs, timeUs - startUs)

    /** How much media the clip has played by [timeUs], whichever way it plays. */
    fun playedOffsetAt(timeUs: Long): Long =
        SpeedCurve.forwardOffset(speed, sourceSpanUs, timeUs - startUs)

    /** Opacity at [timeUs], including the dissolve in, starting from [base]. */
    fun opacityAt(timeUs: Long, base: Float = opacity): Float {
        if (fadeInUs <= 0) return base
        val progress = ((timeUs - startUs).toFloat() / fadeInUs).coerceIn(0f, 1f)
        return base * progress
    }
}

sealed interface RenderSource {
    /**
     * A video file or content URI; [inPointUs] is where the clip starts in the file, and
     * [durationUs] how long the file is (times past it hold the last frame).
     */
    data class Video(
        val path: String,
        val inPointUs: Long = 0,
        val durationUs: Long = Long.MAX_VALUE,
        /** Whether the file has a sound track; silent videos add nothing to the mix. */
        val hasAudio: Boolean = true,
    ) : RenderSource

    /** A still picture already in memory, such as the one the filter tiles show. */
    data class Image(val bitmap: Bitmap) : RenderSource

    /**
     * A picture made when the compositor first needs it: a photo or a text (#534), or one state
     * of a caption (#45). Only what is on screen takes memory. [draw] gives null when there is
     * no picture, as for a photo whose file can't be read.
     */
    class Drawn(
        /** Whether whoever made the picture keeps it to give it out again (the preview does). */
        private val kept: Boolean = false,
        /** Has the picture made in the background, ahead of its time; null where nothing is. */
        val prepare: (() -> Unit)? = null,
        private val draw: () -> Bitmap?,
    ) : RenderSource {
        /**
         * What [block] makes of the picture, which is recycled after it unless it is kept; null
         * when there is no picture.
         */
        fun <T : Any> use(block: (Bitmap) -> T): T? {
            val bitmap = draw() ?: return null
            try {
                return block(bitmap)
            } finally {
                if (!kept) bitmap.recycle()
            }
        }
    }

    /** Sound only (music, voiceover): no picture. */
    data class Audio(val path: String, val inPointUs: Long = 0) : RenderSource

    /**
     * An adjustment clip (#23): no picture of its own; its grade and effects apply to the layers
     * below it.
     */
    data object Adjustment : RenderSource
}

/**
 * A cutout (#50, #51): its settings and, for the person cutout, the masks of the clip's media
 * (a chroma key needs none).
 */
class RenderCutout(val settings: Cutout, val masks: CutoutMasks?)

/**
 * A voice a clip ducks under (#40): where it speaks, in microseconds from the clip's start on the
 * timeline, and how far the clip goes down then.
 */
data class RenderDuck(val speech: List<LongRange>, val depthDb: Float)
