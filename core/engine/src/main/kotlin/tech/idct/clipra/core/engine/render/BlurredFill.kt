package tech.idct.clipra.core.engine.render

import tech.idct.clipra.core.model.BlendMode

/**
 * The Blur background (#334) of one region, the frame or [clip]'s mosaic cell: the clip's
 * picture through its look without the cutout, scaled to cover the region and blurred, drawn at
 * the clip's opacity times [share]. [overClip]: the clip draws over its fill as it is (alone, not
 * in a transition; opaque, blended Normal and not cut out), so where its picture covers the region
 * upright it hides the fill, which is then not drawn at all.
 */
data class Fill(val clip: RenderClip, val share: Float, val overClip: Boolean)

/**
 * Which pictures fill the Blur background (#334), as clipra-desktop's frame plan chooses them
 * (`fills_of`). No GL: [LayerCompositor] draws what [at] returns.
 */
object BlurredFill {
    /**
     * The fills of [timeline] at [timeUs], with [live] values in place of the clips' own: for the
     * frame and each mosaic cell, the lowest video or photo drawn there, L1 up. Hidden layers and
     * clips at opacity 0 don't count. A transition's sides both fill where their region is still
     * free: in the same region the incoming one goes over the outgoing one by the progress, so the
     * two cross-fade, and a side that fills alone fades with the transition. The frame's fill
     * comes first, then the cells' in the order they were found. None without the Blur
     * background.
     */
    fun at(timeline: RenderTimeline, timeUs: Long, live: LiveEdits? = null): List<Fill> {
        if (!timeline.blurredFill) return emptyList()
        // Each fill with its opacity: the clip's times its share.
        val fills = ArrayList<Pair<Fill, Float>>()

        // A clip whose picture fills, where nothing fills yet.
        fun free(clip: RenderClip) = clip.fills && fills.none { it.first.clip.cell == clip.cell }

        for (layer in timeline.layers) {
            if (layer.hidden) continue
            val transition = layer.transitions.firstOrNull { it.isActiveAt(timeUs) }
            val from = transition?.let { t -> layer.clips.firstOrNull { it.id == t.fromClipId } }
            val to = transition?.let { t -> layer.clips.firstOrNull { it.id == t.toClipId } }
            var transitionSeen = false
            for (clip in layer.clips) {
                if (transition != null && from != null && to != null &&
                    (clip.id == from.id || clip.id == to.id)
                ) {
                    if (!transitionSeen) {
                        transitionSeen = true
                        fills += transitionFills(transition, from, to, timeUs, live, ::free)
                    }
                    continue
                }
                if (!clip.isActiveAt(timeUs) || !free(clip)) continue
                val opacity = clip.drawnOpacityAt(timeUs, live)
                if (opacity <= 0f) continue
                val overClip = opacity >= 1f && clip.blend == BlendMode.Normal &&
                    clip.drawnCutout(live) == null
                fills += Fill(clip, 1f, overClip) to opacity
            }
        }
        // Stable: the cells' fills keep their order.
        return fills.filter { it.second > 0f }.map { it.first }.sortedBy { it.clip.cell != null }
    }

    /**
     * The fills of a transition's two sides, each with its opacity: the sides that draw at
     * [timeUs] where nothing fills yet ([free]). Never over their clips: the transition draws
     * them alone first.
     */
    private fun transitionFills(
        transition: RenderTransition,
        from: RenderClip,
        to: RenderClip,
        timeUs: Long,
        live: LiveEdits?,
        free: (RenderClip) -> Boolean,
    ): List<Pair<Fill, Float>> {
        val progress = transition.progressAt(timeUs)
        // Both sides are chosen before either is added, so they can share a region.
        val sides = listOf(from, to).map { clip ->
            val opacity = clip.drawnOpacityAt(timeUs, live)
            clip.takeIf { opacity > 0f && free(it) }?.let { it to opacity }
        }
        val (outgoing, incoming) = sides
        val together = outgoing != null && incoming != null &&
            outgoing.first.cell == incoming.first.cell
        return listOfNotNull(
            outgoing?.let { (clip, opacity) ->
                val share = if (together) 1f else 1 - progress
                Fill(clip, share, overClip = false) to opacity * share
            },
            incoming?.let { (clip, opacity) ->
                Fill(clip, progress, overClip = false) to opacity * progress
            },
        )
    }
}
