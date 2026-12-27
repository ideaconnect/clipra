package tech.idct.clipra.core.engine.render

import tech.idct.clipra.core.model.Animations
import tech.idct.clipra.core.model.Cutout

// What a clip draws at a time, with the values of a gesture in progress ([LiveEdits]) in place
// of its own. The compositor draws a clip with them, and the Blur background (#334) chooses and
// draws its fills with the same ones, so a clip and its fill can't disagree.

/** The clip's transform and opacity from its animation (#33), over its keyframed transform. */
internal fun RenderClip.drawnMotionAt(timeUs: Long, live: LiveEdits?): Animations.Motion =
    motionAt(timeUs, live?.transform(clipId) ?: transformAt(timeUs))

/**
 * The opacity the clip draws with at [timeUs]: its keyframes, its animation and its dissolve in.
 * At 0 or below it draws nothing.
 */
internal fun RenderClip.drawnOpacityAt(
    timeUs: Long,
    live: LiveEdits?,
    motion: Animations.Motion = drawnMotionAt(timeUs, live),
): Float {
    val keyed = live?.opacity(clipId) ?: keyedOpacityAt(timeUs)
    return opacityAt(timeUs, keyed * motion.opacity)
}

/**
 * The settings of the clip's cutout when it draws (#50, #51), or null: a chroma key always does,
 * the person cutout once its masks are made.
 */
internal fun RenderClip.drawnCutout(live: LiveEdits?): Cutout? {
    val cut = cutout ?: return null
    val settings = live?.cutout(clipId) ?: cut.settings
    return settings.takeIf { it.key != null || cut.masks != null }
}
