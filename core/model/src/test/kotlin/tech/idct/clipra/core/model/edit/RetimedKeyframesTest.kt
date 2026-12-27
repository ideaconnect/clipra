package tech.idct.clipra.core.model.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Easing
import tech.idct.clipra.core.model.FaceBox
import tech.idct.clipra.core.model.Keyframe
import tech.idct.clipra.core.model.Keyframed
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.Mask
import tech.idct.clipra.core.model.MaskShape
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.model.Transform
import tech.idct.clipra.core.model.keyframeTimes
import tech.idct.clipra.core.model.maskAt
import tech.idct.clipra.core.model.mediaTimeAt
import tech.idct.clipra.core.model.opacityAt
import tech.idct.clipra.core.model.transformAt
import kotlin.math.abs

/** A new speed or Reverse keeps every keyframe on the picture it was set for (#514). */
class RetimedKeyframesTest {
    private val sec = 1_000_000L
    private val inPoint = 1 * sec
    private val span = 10 * sec

    // Not at 0, so a time on the timeline can't pass for a time in the clip.
    private val start = 3 * sec

    private val speeds = listOf(
        Speed(rate = 2.0),
        Speed(rate = 0.5),
        Speed(reverse = true),
        Speed(rate = 4.0, reverse = true),
        Speed(ramp = "hero"),
        Speed(ramp = "flash_out", reverse = true),
    )

    private fun project(mediaSpan: Long = span) = Project(
        id = "p",
        name = "Retimed",
        media = listOf(MediaAsset("v", "content://v", MediaKind.Video, durationUs = 20 * sec)),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip(
                        id = "c",
                        type = ClipType.Video,
                        startUs = start,
                        durationUs = mediaSpan,
                        source = MediaRef("v", inPoint, inPoint + mediaSpan),
                    ),
                ),
            ),
        ),
    )

    private fun Project.clip(id: String = "c") = findClip(id)!!.second

    /** Where the middle of the face is, across the picture, at [mediaUs] of the media. */
    private fun faceAt(mediaUs: Long) = 0.1f + 0.8f * (mediaUs - inPoint) / span

    /** A face walking across the picture, followed as Follow face does it. */
    private fun followed(): Project {
        val path = (0..span step 200_000).map {
            it to FaceBox(faceAt(inPoint + it), 0.5f, 0.2f, 0.2f)
        }
        return FollowFace("c", path, atUs = start, addIfMissing = "mosaic").apply(project())
    }

    private fun assertMaskOnFace(message: String, clip: Clip) {
        for (frame in 0 until clip.durationUs * 30 / sec) {
            val time = frame * sec / 30
            val face = faceAt(clip.mediaTimeAt(time)!!)
            assertEquals("$message at $time", face, clip.maskAt(time)!!.x, 0.002f)
        }
    }

    /** Four keyframes on all three properties, their easings not the same read backwards. */
    private fun animated(): Project {
        val times = listOf(0L, 1 * sec, 4 * sec, 10 * sec)
        val easings = listOf(Easing.EaseInOut, Easing.EaseInOut, Easing.Linear, Easing.Linear)
        val values = listOf(0.1f, 0.3f, 0.9f, 0.5f)
        fun <T> keyframes(value: (Float) -> T) =
            times.indices.map { Keyframe(times[it], value(values[it]), easings[it]) }
        val mask = Mask(shape = MaskShape.Oval)
        val clip = project().clip().copy(
            transform = Keyframed(Transform(), keyframes { Transform(x = it) }),
            opacity = Keyframed(1f, keyframes { it }),
            mask = mask,
            maskKeyframes = keyframes { mask.copy(x = it) },
        )
        return project().replaceClip(clip)
    }

    @Test
    fun aFollowedMaskStaysOnTheFace() {
        val followed = followed()
        for (speed in speeds) {
            val history = EditHistory(followed)
            val edited = history.apply(SetSpeed("c", speed))
            assertMaskOnFace("$speed", edited.clip())
            assertEquals(followed, history.undo())
        }
    }

    @Test
    fun aFollowedMaskStaysOnTheFaceInBothPartsOfASplit() {
        val split = SplitClip("c", start + 4 * sec) { "r" }.apply(followed())
        val before = split.clip("r").maskKeyframes
        assertTrue(before.first().timeUs < 0)
        for (speed in speeds) {
            for (part in listOf("c", "r")) {
                assertMaskOnFace("$speed $part", SetSpeed(part, speed).apply(split).clip(part))
            }
            // Back at 1x the right part has all its keyframes, those before its start too.
            val changed = SetSpeed("r", speed).apply(split)
            val after = SetSpeed("r", Speed()).apply(changed).clip("r").maskKeyframes
            assertEquals("$speed", before.map { it.value }, after.map { it.value })
            before.zip(after).forEach { (old, new) ->
                assertTrue("$speed: $old vs $new", abs(old.timeUs - new.timeUs) <= 5)
            }
        }
    }

    @Test
    fun reversedTheAnimationRunsBackwardsAndReversedAgainItIsAsItWas() {
        val project = animated()
        val old = project.clip()
        val reversed = SetSpeed("c", Speed(reverse = true)).apply(project)
        val new = reversed.clip()
        for (time in 0..span step 50_000) {
            val mirrored = span - time
            assertEquals(
                "transform at $time",
                old.transformAt(mirrored).x,
                new.transformAt(time).x,
                1e-5f,
            )
            assertEquals("opacity at $time", old.opacityAt(mirrored), new.opacityAt(time), 1e-5f)
            assertEquals("mask at $time", old.maskAt(mirrored)!!.x, new.maskAt(time)!!.x, 1e-5f)
        }
        assertEquals(project, SetSpeed("c", Speed()).apply(reversed))
    }

    @Test
    fun fromOneReversedSpeedToAnotherTheKeyframesAreNotTurnedAgain() {
        val reversed = SetSpeed("c", Speed(reverse = true)).apply(animated())
        val old = reversed.clip()
        val fast = SetSpeed("c", Speed(rate = 2.0, reverse = true)).apply(reversed).clip()

        fun <T> List<Keyframe<T>>.halved() = map { it.copy(timeUs = it.timeUs / 2) }
        assertEquals(old.transform.keyframes.halved(), fast.transform.keyframes)
        assertEquals(old.opacity.keyframes.halved(), fast.opacity.keyframes)
        assertEquals(old.maskKeyframes.halved(), fast.maskKeyframes)
    }

    @Test
    fun keyframesStayOnTheirPicturesAtANewSpeed() {
        val project = animated()
        val fast = SetSpeed("c", Speed(rate = 2.0)).apply(project)
        assertEquals(listOf(0L, sec / 2, 2 * sec, 5 * sec), fast.clip().keyframeTimes)
        assertEquals(project, SetSpeed("c", Speed()).apply(fast))
        for (speed in speeds) {
            val times = SetSpeed("c", speed).apply(project).clip().keyframeTimes
            assertEquals("$speed: $times", 4, times.size)
        }
    }

    @Test
    fun aDetachedSoundsSpeedMovesTheVideosKeyframesToo() {
        val ids = ArrayDeque(listOf("s", "L2", "g"))
        val extracted = ExtractAudio("c") { ids.removeFirst() }.apply(followed())
        for (speed in speeds) {
            for (picked in listOf("s", "c")) {
                val edited = SetSpeed(picked, speed).apply(extracted)
                assertMaskOnFace("$speed on $picked", edited.clip())
            }
        }
    }

    @Test
    fun theSpeedTheClipHasAlreadyChangesNothing() {
        val times = listOf(1_234_567L, 2_333_335L)
        for (speed in speeds + Speed(rate = 0.25) + Speed(ramp = "bullet")) {
            val atSpeed = SetSpeed("c", speed).apply(project())
            // Put in after the speed, so they are not rounded to it already.
            val keyed = atSpeed.replaceClip(
                atSpeed.clip().copy(
                    transform = Keyframed(Transform(), times.map { Keyframe(it, Transform()) }),
                    opacity = Keyframed(1f, times.map { Keyframe(it, 1f) }),
                    mask = Mask(shape = MaskShape.Oval),
                    maskKeyframes = times.map { Keyframe(it, Mask(shape = MaskShape.Oval)) },
                ),
            )
            val history = EditHistory(keyed)
            history.apply(SetSpeed("c", speed))
            assertFalse("$speed", history.canUndo)
        }
    }

    @Test
    fun aKeyframeAtTheClipsEndStaysInTheClip() {
        val all = speeds + Speed() + Speed(rate = 4.0) + Speed(rate = 0.25) +
            Speed(ramp = "flash_out") + Speed(ramp = "bullet")
        for (mediaSpan in 5 * sec - 5..5 * sec + 5) {
            for (from in all) {
                val atSpeed = SetSpeed("c", from).apply(project(mediaSpan))
                val ends = listOf(0L, atSpeed.clip().durationUs)
                val keyed = atSpeed.replaceClip(
                    atSpeed.clip().copy(
                        transform = Keyframed(Transform(), ends.map { Keyframe(it, Transform()) }),
                        opacity = Keyframed(1f, ends.map { Keyframe(it, 1f) }),
                        mask = Mask(shape = MaskShape.Oval),
                        maskKeyframes = ends.map { Keyframe(it, Mask(shape = MaskShape.Oval)) },
                    ),
                )
                for (to in all) {
                    val clip = SetSpeed("c", to).apply(keyed).clip()
                    val times = clip.keyframeTimes
                    assertTrue(
                        "$mediaSpan us, $from to $to: $times in ${clip.durationUs}",
                        times.size == 2 && times.all { it in 0..clip.durationUs },
                    )
                }
            }
        }
    }
}
