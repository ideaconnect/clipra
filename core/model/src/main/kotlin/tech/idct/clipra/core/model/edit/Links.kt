package tech.idct.clipra.core.model.edit

import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.LinkGroup
import tech.idct.clipra.core.model.Project
import kotlin.math.abs

// Linked clips (a caption and its source, detached audio and its video) move and get cut
// together. These helpers find a clip's partners and move clips together.

/** The other clips in [clipId]'s link groups. */
fun Project.linkedPartners(clipId: String): Set<String> =
    links.filter { clipId in it.clipIds }.flatMap { it.clipIds }.toSet() - clipId

/**
 * Every clip reached from [clipId] through [linkedPartners], chained as far as the links go,
 * without [clipId] itself (#352): a caption linked to a detached sound, not to its video, is
 * reached through the sound's own partners.
 */
fun Project.linkedChain(clipId: String): Set<String> {
    val seen = mutableSetOf(clipId)
    val queue = ArrayDeque(listOf(clipId))
    while (queue.isNotEmpty()) {
        for (id in linkedPartners(queue.removeFirst())) if (seen.add(id)) queue += id
    }
    return seen - clipId
}

/**
 * The clips that go with [clip] when it is deleted: everything linked to it, as far as the
 * links reach, or none for a caption, which goes alone (#179). Copy and Cut take the same clips
 * along (#340, #352).
 */
internal fun Project.takenAlong(clip: Clip): Set<String> =
    if (clip.type == ClipType.Caption) emptySet() else linkedChain(clip.id)

/**
 * [clip]'s detached sound, or the video a detached sound came from (#41): linked partners that
 * play in step with it (same start and length, and the same media at the same speed to the
 * rounding a trim leaves, #510). A speed change keeps them in step. Trims don't change what plays
 * when, so a partner trimmed apart (a J or L cut) stays in sync but no longer counts as in step.
 */
internal fun Project.inStep(clip: Clip): List<Clip> = linkedPartners(clip.id)
    .mapNotNull { findClip(it)?.second }
    .filter {
        (it.type == ClipType.Audio || it.type == ClipType.Video) &&
            it.startUs == clip.startUs && it.durationUs == clip.durationUs && it.playsAs(clip)
    }

/** The same media at the same speed, to the rounding a trim leaves ([ROUNDING_US]). */
private fun Clip.playsAs(other: Clip): Boolean {
    val a = source ?: return false
    val b = other.source ?: return false
    return a.mediaId == b.mediaId &&
        abs(a.inPointUs - b.inPointUs) <= ROUNDING_US &&
        abs(a.outPointUs - b.outPointUs) <= ROUNDING_US &&
        speed.copy(rampFrom = other.speed.rampFrom, rampTo = other.speed.rampTo) == other.speed &&
        abs(speed.rampFrom - other.speed.rampFrom) <= 0.001f &&
        abs(speed.rampTo - other.speed.rampTo) <= 0.001f
}

/** Shifts [clipIds] by [deltaUs] on their own layers, refusing overlaps and locked layers. */
internal fun Project.shiftClips(clipIds: Set<String>, deltaUs: Long): Project {
    if (clipIds.isEmpty() || deltaUs == 0L) return this
    return copy(
        layers = layers.map { layer ->
            if (layer.clips.none { it.id in clipIds }) return@map layer
            layer.requireUnlocked()
            val shifted = layer.clips.map { clip ->
                if (clip.id !in clipIds) return@map clip
                val start = clip.startUs + deltaUs
                if (start < 0) throw EditRejected(EditRejected.Reason.OutOfRange)
                clip.copy(startUs = start)
            }.sortedBy { it.startUs }
            if (shifted.zipWithNext().any { (a, b) -> a.overlaps(b) }) {
                throw EditRejected(EditRejected.Reason.Overlap)
            }
            layer.copy(clips = shifted)
        },
    )
}

/** Removes clips everywhere, and from link groups; groups left with one clip are dropped. */
internal fun Project.removeClips(clipIds: Set<String>): Project = copy(
    layers = layers.map { layer ->
        if (layer.clips.any { it.id in clipIds }) layer.requireUnlocked()
        layer.copy(clips = layer.clips.filter { it.id !in clipIds })
    },
    links = links.map { it.copy(clipIds = it.clipIds - clipIds) }.filter { it.clipIds.size > 1 },
    transcripts = transcripts.filter { it.clipId !in clipIds },
)

internal fun Project.replaceClip(updated: Clip): Project = copy(
    layers = layers.map { layer ->
        layer.copy(clips = layer.clips.map { if (it.id == updated.id) updated else it })
    },
)

internal fun Project.addLink(groupId: String, clipIds: List<String>): Project =
    copy(links = links + LinkGroup(groupId, clipIds))

/**
 * Puts [moved] in their new places on their own layers, refusing overlaps, locked layers and a
 * start before 0.
 */
internal fun Project.placeClips(moved: List<Clip>): Project {
    if (moved.isEmpty()) return this
    val ids = moved.map { it.id }.toSet()
    return copy(
        layers = layers.map { layer ->
            val mine = moved.filter { clip -> layer.clips.any { it.id == clip.id } }
            if (mine.isEmpty()) return@map layer
            layer.requireUnlocked()
            if (mine.any { it.startUs < 0 }) throw EditRejected(EditRejected.Reason.OutOfRange)
            mine.fold(layer.copy(clips = layer.clips.filter { it.id !in ids })) { l, c ->
                l.withClip(c)
            }
        },
    )
}
