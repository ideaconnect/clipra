package tech.idct.clipra.core.engine.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The seek to a frame in open groups of pictures (#502), in files that seek as Android's do. */
class KeyFramesTest {
    /**
     * [GROUPS] groups of [size] frames at [fps]. The last [leading] frames ahead of each key frame
     * but the first come after it in the file. With [cutAt] it was cut at that key frame, so the
     * frames that lead it are the first to show.
     */
    private class Video(val fps: Int, val size: Int, val leading: Int, val cutAt: Int = 0) {
        /** The frames' numbers, in the order they have in the file. */
        val frames: List<Int> = (0 until GROUPS).flatMap { group ->
            val key = group * size
            val led = if (group == 0) 0 else leading
            val end = key + size - if (group == GROUPS - 1) 0 else leading
            listOf(key) + (key - led until key) + (key + 1 until end)
        }.let { it.drop(it.indexOf(cutAt)) }

        fun timeUs(frame: Int): Long = frame * 1_000_000L / fps

        fun isKey(frame: Int): Boolean = frame % size == 0

        /**
         * `SEEK_TO_PREVIOUS_SYNC` as Android's MP4 extractor does it (`SampleTable`): by time to
         * the last frame at or before [us], or to the first one, and from there back in the file.
         */
        fun seek(us: Long): Long {
            val shown = frames.filter { timeUs(it) <= us }.maxOrNull() ?: frames.min()
            return timeUs(frames.take(frames.indexOf(shown) + 1).last(::isKey))
        }

        override fun toString() = "$leading of $size frames lead at $fps fps"
    }

    @Test
    fun everyFrameIsDecodedFromTheKeyFrameThatShowsLastBeforeIt() {
        val videos =
            listOf(Video(30, 30, 0), Video(30, 30, 2), Video(30, 34, 16), Video(10, 34, 16))
        for (video in videos) {
            val times = video.frames.sorted().map(video::timeUs)
            // What makes the loop necessary: one seek ends too late for each frame that leads.
            assertEquals("$video", 2 * video.leading, times.count { video.seek(it) > it })

            val keys = video.frames.filter(video::isKey).map(video::timeUs)
            val expected = times.map { us -> keys.last { it <= us } }
            assertEquals("$video", expected, times.map { keyFrameOf(it, video::seek) })
        }
    }

    /** Nothing in the file is decoded earlier, so it is where the search has to end. */
    @Test
    fun aheadOfTheFirstKeyFrameItIsThatOne() {
        val cut = Video(30, 30, 2, cutAt = 30)
        for (us in listOf(0L, 500_000L, cut.timeUs(28), cut.timeUs(29), cut.timeUs(30))) {
            assertEquals("$us", 1_000_000L, keyFrameOf(us, cut::seek))
        }
    }

    /** Below 0 the extractor doesn't move, or the search would never end. */
    @Test
    fun itNeverSeeksBelowZeroByItself() {
        val asked = mutableListOf<Long>()
        fun seek(us: Long): Long = 100_000L.also { asked += us }

        assertEquals(100_000L, keyFrameOf(33_333, ::seek))
        assertEquals(listOf(33_333L, 23_333L, 3_333L, 0L), asked)

        // A frame that was cut off: the caller's own time, once.
        asked.clear()
        assertEquals(100_000L, keyFrameOf(-33_333, ::seek))
        assertEquals(listOf(-33_333L), asked)
    }

    @Test
    fun atTheEndOfTheFileThereIsNone() {
        assertNull(keyFrameOf(3_000_000) { null })
    }

    private companion object {
        const val GROUPS = 3
    }
}
