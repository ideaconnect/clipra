package tech.idct.clipra.core.model.edit

import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Transcript

// Copy, Cut and Paste of clips (#340). Cut is Copy, then the editor's Delete, so a copy takes
// along exactly the clips that Delete removes with the clip.

/**
 * What Copy and Cut keep for Paste (#340): the clip [clipId] and the clips Delete takes along
 * with it, each with the id of the layer it was on, bottom layer first ([clips]); the link
 * groups among them ([links]); and their [transcripts]. It is a snapshot: later edits of the
 * project don't change it, and it can be pasted again and again.
 */
data class CopiedClips(
    val clipId: String,
    val clips: List<Pair<String, Clip>>,
    val links: List<List<String>>,
    val transcripts: List<Transcript>,
) {
    companion object {
        /** [clipId] and the clips that go with it, as [project] has them now. */
        fun of(project: Project, clipId: String): CopiedClips {
            val (_, clip) = project.clipWithLayer(clipId)
            val ids = project.takenAlong(clip) + clipId
            return CopiedClips(
                clipId = clipId,
                clips = project.layers.flatMap { layer ->
                    layer.clips.filter { it.id in ids }.map { layer.id to it }
                },
                links = project.links.map { group -> group.clipIds.filter { it in ids } }
                    .filter { it.size > 1 },
                transcripts = project.transcripts.filter { it.clipId in ids },
            )
        }
    }
}

/**
 * Paste (#340): a copy of [copied] with the copied clip at [atUs] and the clips that came with
 * it at the same offsets from it, as one undo step. Nothing else moves. Each copy goes on the
 * layer it was copied from when that layer is unlocked and free for its whole length, else on
 * the first such layer above it, else on a new layer on top, so it never lands below where it
 * was. A copy whose layer is gone goes on a new layer on top, which the other copies from that
 * layer share. A copy that would start before 0 refuses the paste (as Move refuses it for a
 * partner). Every copy gets a new id, the copied clip's copy the first one [newId] returns; the
 * link groups are made again among the copies, and the transcripts are copied to them.
 */
class PasteClips(
    private val copied: CopiedClips,
    private val atUs: Long,
    private val newId: () -> String = ::randomId,
) : EditCommand {
    override fun apply(project: Project): Project {
        val anchor = copied.clips.first { (_, clip) -> clip.id == copied.clipId }.second
        val shiftUs = atUs - anchor.startUs
        if (copied.clips.any { (_, clip) -> clip.startUs + shiftUs < 0 }) {
            throw EditRejected(EditRejected.Reason.OutOfRange)
        }
        val ids = mutableMapOf(copied.clipId to newId())
        for ((_, clip) in copied.clips) ids.getOrPut(clip.id, newId)
        // The new layer made for each layer that is gone, so its clips stay together.
        val madeFor = mutableMapOf<String, String>()
        var edited = project
        for ((layerId, clip) in copied.clips) {
            val placed = clip.copy(id = ids.getValue(clip.id), startUs = clip.startUs + shiftUs)
            val own = edited.layerIndexOf(madeFor[layerId] ?: layerId)
            val free = if (own < 0) {
                null
            } else {
                edited.layers.drop(own).firstOrNull { layer ->
                    !layer.locked && layer.clips.none { it.overlaps(placed) }
                }
            }
            val target = if (free != null) {
                LayerTarget.Existing(free.id)
            } else {
                val layer = newId()
                if (own < 0) madeFor[layerId] = layer
                LayerTarget.NewOnTop(layer)
            }
            edited = AddClip(placed, target).apply(edited)
        }
        for (group in copied.links) edited = edited.addLink(newId(), group.map(ids::getValue))
        val transcripts = copied.transcripts.map { it.copy(clipId = ids.getValue(it.clipId)) }
        return edited.copy(transcripts = edited.transcripts + transcripts)
    }
}
