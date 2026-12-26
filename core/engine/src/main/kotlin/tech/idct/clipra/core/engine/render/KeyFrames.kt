package tech.idct.clipra.core.engine.render

import android.media.MediaExtractor

/**
 * Moves the selected video track to the key frame that the frame at [atUs] is decoded from
 * ([keyFrameOf]) and returns that key frame's time, or null at the end of the file. Both times are
 * the extractor's (`TrackOffset`).
 */
internal fun MediaExtractor.seekToKeyFrameOf(atUs: Long): Long? = keyFrameOf(atUs) { us ->
    seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    if (sampleTrackIndex < 0) null else sampleTime
}

/**
 * Has [seek] move to the key frame that the frame at [atUs] is decoded from. [seek] goes to the key
 * frame before a time and returns that key frame's own time, or null at the end of the file; so
 * does this.
 *
 * One seek isn't enough in an open group of pictures (#502). The last frames ahead of a key frame
 * come after it in the file there, and refer to the group before. Android looks for the last frame
 * at or before the time, then for the last key frame ahead of that one in the file, which for
 * those frames is the one they lead: it shows too late, and a decoder that starts there can't give
 * them. The frame just before that key frame leads it too, so this goes back further and further,
 * until the key frame shows in time. How far that is depends on the file: x265 lets up to 16 frames
 * lead a key frame, each as long as the frame rate makes it.
 *
 * It ends at 0, since from Android 11 on the extractor doesn't move for a time below that. So where
 * a video was cut without encoding on such frames, those ahead of its first key frame stay out of
 * reach there.
 */
internal fun keyFrameOf(atUs: Long, seek: (Long) -> Long?): Long? {
    var us = atUs
    var stepUs = FIRST_STEP_US
    var keyUs = seek(us)
    while (keyUs != null && keyUs > atUs && us > 0) {
        us = maxOf(0, us - stepUs)
        stepUs *= 2
        keyUs = seek(us)
    }
    return keyUs
}

/** Less than most frames last. It doubles, so that no file takes many seeks. */
private const val FIRST_STEP_US = 10_000L
