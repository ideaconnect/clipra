package tech.idct.clipra.core.model.edit

import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.Easing
import tech.idct.clipra.core.model.Keyframe
import tech.idct.clipra.core.model.Keyframed
import tech.idct.clipra.core.model.Mask
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.keyframeAt
import tech.idct.clipra.core.model.maskAt
import tech.idct.clipra.core.model.maskKeyframed
import tech.idct.clipra.core.model.mediaTimeAt
import tech.idct.clipra.core.model.movedKeyframe
import tech.idct.clipra.core.model.opacityAt
import tech.idct.clipra.core.model.shifted
import tech.idct.clipra.core.model.timelineAt
import tech.idct.clipra.core.model.transformAt
import tech.idct.clipra.core.model.withKeyframe
import tech.idct.clipra.core.model.withoutKeyframe

/** What a keyframe holds: the clip's place and opacity (Layers board), or its mask (Masks). */
enum class KeyframeTarget { Transform, Mask }

/**
 * The keyframe button (#21): at [atUs] (timeline time), adds a keyframe holding the clip's values
 * there, or deletes the one already there. [KeyframeTarget.Transform] keys the transform and the
 * opacity together; [KeyframeTarget.Mask] the mask.
 */
data class ToggleKeyframe(val clipId: String, val atUs: Long, val target: KeyframeTarget) :
    EditCommand {
    override fun apply(project: Project): Project {
        val (layer, clip) = project.clipWithLayer(clipId)
        layer.requireUnlocked()
        val time = atUs - clip.startUs
        if (time !in 0..clip.durationUs) throw EditRejected(EditRejected.Reason.OutOfRange)
        val updated = when (target) {
            KeyframeTarget.Transform -> {
                val there = clip.transform.keyframeAt(time) != null ||
                    clip.opacity.keyframeAt(time) != null
                if (there) {
                    clip.copy(
                        transform = clip.transform.withoutKeyframe(time),
                        opacity = clip.opacity.withoutKeyframe(time),
                    )
                } else {
                    clip.copy(
                        transform = clip.transform.withKeyframe(time, clip.transformAt(time)),
                        opacity = clip.opacity.withKeyframe(time, clip.opacityAt(time)),
                    )
                }
            }

            KeyframeTarget.Mask -> {
                val keyed = clip.maskKeyframed ?: throw EditRejected(EditRejected.Reason.OutOfRange)
                val toggled = if (keyed.keyframeAt(time) != null) {
                    keyed.withoutKeyframe(time)
                } else {
                    keyed.withKeyframe(time, clip.maskAt(time)!!)
                }
                clip.withMask(toggled)
            }
        }
        return project.replaceClip(updated)
    }
}

/** Moves the keyframes at [fromUs] to [toUs] (clip time, kept within the clip). */
data class MoveKeyframe(val clipId: String, val fromUs: Long, val toUs: Long) : EditCommand {
    override fun apply(project: Project): Project {
        val (layer, clip) = project.clipWithLayer(clipId)
        layer.requireUnlocked()
        val to = toUs.coerceIn(0, clip.durationUs)
        val mask = clip.maskKeyframed?.movedKeyframe(fromUs, to)
        val moved = clip.copy(
            transform = clip.transform.movedKeyframe(fromUs, to),
            opacity = clip.opacity.movedKeyframe(fromUs, to),
        )
        return project.replaceClip(if (mask == null) moved else moved.withMask(mask))
    }
}

/** How the move from the keyframes at [atUs] (clip time) to the next ones goes. */
data class SetKeyframeEasing(val clipId: String, val atUs: Long, val easing: Easing) : EditCommand {
    override fun apply(project: Project): Project {
        val (layer, clip) = project.clipWithLayer(clipId)
        layer.requireUnlocked()
        fun <T> Keyframed<T>.eased() =
            keyframeAt(atUs)?.let { withKeyframe(it.timeUs, it.value, easing) } ?: this
        val mask = clip.maskKeyframed?.eased()
        val eased = clip.copy(transform = clip.transform.eased(), opacity = clip.opacity.eased())
        return project.replaceClip(if (mask == null) eased else eased.withMask(mask))
    }
}

private fun Clip.withMask(keyed: Keyframed<Mask>) =
    copy(mask = keyed.value, maskKeyframes = keyed.keyframes)

/** Every keyframe [byUs] later in clip time: a trim or split keeps them on the timeline. */
internal fun Clip.withKeyframesShifted(byUs: Long): Clip = copy(
    transform = transform.shifted(byUs),
    opacity = opacity.shifted(byUs),
    maskKeyframes = maskKeyframes.map { it.copy(timeUs = it.timeUs + byUs) },
)

/**
 * Every keyframe where this clip plays its picture now, after a new speed or Reverse (#514).
 * [before] is the clip as it was. Keyframes in the clip stay in it; those a split or trim left
 * outside stay outside.
 */
internal fun Clip.withKeyframesRetimed(before: Clip): Clip {
    // The speed it has already: rounding alone would move keyframes, as an undo step.
    if (speed == before.speed && durationUs == before.durationUs) return this

    fun retimed(atUs: Long): Long {
        val media = before.mediaTimeAt(atUs) ?: return atUs
        val moved = (timelineAt(media) ?: return atUs) - startUs
        // Rounding can put a keyframe at the clip's end just past it, where it has no marker.
        return if (atUs in 0..before.durationUs) moved.coerceIn(0, durationUs) else moved
    }

    fun <T> List<Keyframe<T>>.retimed(): List<Keyframe<T>> {
        val moved = map { it.copy(timeUs = retimed(it.timeUs)) }
        if (speed.reverse == before.speed.reverse) return moved
        // Turned round, each easing goes to the keyframe that is now the earlier one of its
        // two. The last one shapes nothing and stays last, so Reverse twice changes nothing.
        val shaping = moved.dropLast(1).asReversed() + moved.takeLast(1)
        return moved.asReversed().zip(shaping) { keyframe, from ->
            keyframe.copy(easing = from.easing)
        }
    }

    return copy(
        transform = transform.copy(keyframes = transform.keyframes.retimed()),
        opacity = opacity.copy(keyframes = opacity.keyframes.retimed()),
        maskKeyframes = maskKeyframes.retimed(),
    )
}
