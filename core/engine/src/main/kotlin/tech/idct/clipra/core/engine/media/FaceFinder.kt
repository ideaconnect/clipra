package tech.idct.clipra.core.engine.media

import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.FaceBox
import tech.idct.clipra.core.model.FaceSample
import tech.idct.clipra.core.model.MediaAsset

/**
 * Follow face's search (#52): where the face is along a clip. [FaceTracks] does it on the
 * device with the short-range face detector; a JVM test stands in for it (#336).
 */
interface FaceFinder {
    /**
     * Where the face is along [clip] (clip time), sample by sample; null where none was seen.
     * The face is the one nearest [near] at [atUs] (clip time), or the surest one there.
     * [onProgress] gets 0 to 1; [stopped] ends it early (null comes back). Null also comes back
     * when the media can't be read. See [FaceTracks.find].
     */
    fun find(
        asset: MediaAsset,
        clip: Clip,
        atUs: Long,
        near: FaceBox?,
        onProgress: (Float) -> Unit,
        stopped: () -> Boolean,
    ): List<FaceSample>?
}
