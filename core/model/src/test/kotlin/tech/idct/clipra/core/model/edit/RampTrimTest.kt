package tech.idct.clipra.core.model.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.model.SpeedCurve
import tech.idct.clipra.core.model.mediaTimeAt
import tech.idct.clipra.core.model.timelineAt
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Trims on a speed ramp (#510): a clip trimmed outwards, or dragged back over what an earlier
 * trim took, gets the media the ramp plays there, and stays in sync and in step with its sound.
 */
class RampTrimTest {
    private val sec = 1_000_000L

    private val constants = listOf(0.5, 1.5, 2.0, 4.0).map { Speed(rate = it) }

    /** The five presets and a Custom ramp with three speeds of its own. */
    private val everyRamp = SpeedCurve.ramps.keys.map { Speed(ramp = it) } +
        Speed(ramp = SpeedCurve.CUSTOM, custom = listOf(3f, 0.3f, 2f))

    private val forwardsAndReversed = listOf(false, true)

    /** Media lengths that a speed rounds: eight in a row, and two of no round number. */
    private val lengths = (5_000_000L..5_000_007L) + listOf(1_234_567L, 9_876_543L)

    private val fiveSeconds = MediaRef("v", 40 * sec, 45 * sec)

    /** "a" from 20 s, alone on its layer, playing [media] of a file of [fileUs]. */
    private fun project(media: MediaRef = fiveSeconds, fileUs: Long = 100 * sec) = Project(
        id = "p",
        name = "Trim",
        media = listOf(
            MediaAsset("v", "content://v", MediaKind.Video, durationUs = fileUs, hasAudio = true),
        ),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip(
                        "a",
                        ClipType.Video,
                        startUs = 20 * sec,
                        durationUs = media.outPointUs - media.inPointUs,
                        source = media,
                    ),
                ),
            ),
        ),
    )

    /** [project] with the sound of "a" detached as "s". */
    private fun detached(project: Project): Project {
        val ids = ArrayDeque(listOf("s", "L2", "g"))
        return ExtractAudio("a") { ids.removeFirst() }.apply(project)
    }

    private fun Project.clip(id: String) = findClip(id)!!.second

    private fun Project.trim(edge: Edge, toUs: Long) = TrimClip("a", edge, toUs).apply(this)

    /** Each edge, where it is, and which way is inwards. */
    private fun Clip.edges() = listOf(Triple(Edge.Start, startUs, 1), Triple(Edge.End, endUs, -1))

    /** "a" is as long as its media plays, and plays every moment when "s" does. */
    private fun assertInSync(project: Project, what: String) {
        val picture = project.clip("a")
        val sound = project.clip("s")
        val media = picture.source!!
        val span = media.outPointUs - media.inPointUs
        val off = picture.durationUs - SpeedCurve.timelineDuration(picture.speed, span)
        assertTrue("$what: $off us longer than its media", abs(off) <= 5)
        val from = maxOf(picture.startUs, sound.startUs)
        for (atUs in from..minOf(picture.endUs, sound.endUs) step 100_000L) {
            val seen = picture.mediaTimeAt(atUs - picture.startUs)!!
            val heard = sound.mediaTimeAt(atUs - sound.startUs)!!
            assertTrue("$what at $atUs: $seen vs $heard", abs(seen - heard) <= 10)
        }
    }

    @Test
    fun aRampTrimmedOutwardsStaysInSync() {
        for (ramp in everyRamp) {
            for (reverse in forwardsAndReversed) {
                val speed = ramp.copy(reverse = reverse)
                val ramped = SetSpeed("a", speed).apply(detached(project()))
                val whole = ramped.clip("a")
                for ((edge, oldUs, inwards) in whole.edges()) {
                    for (percent in listOf(0, 10, 40, 80)) {
                        val cutUs = oldUs + inwards * whole.durationUs * percent / 100
                        val trimmed = ramped.trim(edge, cutUs)
                        val targets = listOf(
                            (cutUs + oldUs) / 2,
                            oldUs,
                            oldUs - inwards * sec / 2,
                            oldUs - inwards * 2 * sec,
                        )
                        for (toUs in targets) {
                            val what = "$speed, $edge in by $percent % then to $toUs"
                            assertInSync(trimmed.trim(edge, toUs), what)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun aRampGoesOnOutsideAClip() {
        for (ramp in everyRamp) {
            for (reverse in forwardsAndReversed) {
                val speed = ramp.copy(reverse = reverse)
                val whole = SetSpeed("a", speed).apply(project()).clip("a").copy(startUs = 0)
                fun fifth(n: Int) = whole.durationUs * n / 5
                for ((from, to) in listOf(0 to 2, 2 to 5, 1 to 3, 3 to 5)) {
                    val part = whole.played(fifth(from), fifth(to)).copy(startUs = fifth(from))
                    for (t in -2 * sec..whole.durationUs + 2 * sec step 50_000L) {
                        val what = "$speed, part $from-$to at $t"
                        val media = whole.mediaTimeAt(t)!!
                        val seen = part.mediaTimeAt(t - part.startUs)!!
                        assertTrue("$what: $media vs $seen", abs(media - seen) <= 5)
                        val back = part.timelineAt(seen)!!
                        assertTrue("$what: back at $back", abs(t - back) <= 10)
                    }
                }
                val points = SpeedCurve.points(speed)!!
                val beyond = listOf(
                    -2 * sec to points.first(),
                    whole.durationUs + sec to points.last(),
                )
                for ((fromUs, point) in beyond) {
                    val played = whole.mediaTimeAt(fromUs + sec)!! - whole.mediaTimeAt(fromUs)!!
                    val off = abs(played) - (point.toDouble() * sec).roundToLong()
                    assertTrue("$speed from $fromUs: $off us", abs(off) <= 1)
                }
            }
        }
    }

    @Test
    fun aClipTrimmedBackGetsAllOfItsFile() {
        for (fileUs in lengths) {
            for (picked in constants + everyRamp) {
                for (reverse in forwardsAndReversed) {
                    val speed = picked.copy(reverse = reverse)
                    val file = project(MediaRef("v", 0, fileUs), fileUs)
                    val sped = SetSpeed("a", speed).apply(file)
                    val old = sped.clip("a")
                    for ((edge, oldUs, inwards) in old.edges()) {
                        for (percent in listOf(10, 30, 70)) {
                            val what = "$speed, $fileUs us, $edge in by $percent %"
                            val cutUs = oldUs + inwards * old.durationUs * percent / 100
                            val trimmed = sped.trim(edge, cutUs)

                            val back = trimmed.trim(edge, oldUs).clip("a")
                            assertEquals(what, old.startUs, back.startUs)
                            assertEquals(what, old.durationUs, back.durationUs)
                            val media = back.source!!
                            assertTrue("$what: $media", media.inPointUs in 0..5)
                            assertTrue("$what: $media", media.outPointUs in fileUs - 5..fileUs)

                            val past = assertThrows(what, EditRejected::class.java) {
                                trimmed.trim(edge, oldUs - inwards * 10_000)
                            }
                            assertEquals(what, EditRejected.Reason.OutOfRange, past.reason)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun aPictureTrimmedBackIsInStepWithItsSound() {
        val slow = Speed(rate = 0.25)
        for (lengthUs in lengths) {
            val media = MediaRef("v", 40 * sec, 40 * sec + lengthUs)
            for (picked in constants + everyRamp) {
                for (reverse in forwardsAndReversed) {
                    val speed = picked.copy(reverse = reverse)
                    val sped = SetSpeed("a", speed).apply(detached(project(media)))
                    val old = sped.clip("a")
                    for ((edge, oldUs, inwards) in old.edges()) {
                        for (percent in listOf(10, 30, 70)) {
                            val what = "$speed, $lengthUs us, $edge in by $percent %"
                            val cutUs = oldUs + inwards * old.durationUs * percent / 100
                            val trimmed = sped.trim(edge, cutUs)

                            val back = trimmed.trim(edge, oldUs)
                            for (changed in listOf("a", "s")) {
                                val edited = SetSpeed(changed, slow).apply(back)
                                val picture = edited.clip("a")
                                val sound = edited.clip("s")
                                assertEquals("$what, $changed", slow, picture.speed)
                                assertEquals("$what, $changed", slow, sound.speed)
                                assertEquals("$what, $changed", picture.startUs, sound.startUs)
                                assertEquals(
                                    "$what, $changed",
                                    picture.durationUs,
                                    sound.durationUs,
                                )
                                val seen = picture.source!!
                                val heard = sound.source!!
                                assertTrue(
                                    "$what, $changed: $seen vs $heard",
                                    abs(seen.inPointUs - heard.inPointUs) <= 5 &&
                                        abs(seen.outPointUs - heard.outPointUs) <= 5,
                                )
                            }

                            // 10 ms short of the old edge is a real trim.
                            val short = trimmed.trim(edge, oldUs + inwards * 10_000)
                            val edited = SetSpeed("a", slow).apply(short)
                            assertEquals(what, sped.clip("s").speed, edited.clip("s").speed)
                        }
                    }
                }
            }
        }
    }

    /** The lengths a clip is cut down to: about one frame, and two seconds. */
    private val pieces = listOf(34_000L, 2 * sec)

    /**
     * Gives [check] every ramp, forwards and reversed, on a clip that plays its whole file with
     * its sound detached: files of [seconds], and of a length that rounds otherwise.
     */
    private fun forWholeFiles(vararg seconds: Long, check: (Project, String) -> Unit) {
        for (fileUs in seconds.flatMap { listOf(it * sec, it * sec + 23_757) }) {
            for (picked in everyRamp) {
                for (reverse in forwardsAndReversed) {
                    val speed = picked.copy(reverse = reverse)
                    val file = detached(project(MediaRef("v", 0, fileUs), fileUs))
                    check(SetSpeed("a", speed).apply(file), "$speed, $fileUs us")
                }
            }
        }
    }

    /** [back] has "a" where [old] has it, playing the same media to 50 us. */
    private fun assertBack(old: Project, back: Project, what: String) {
        val was = old.clip("a")
        val now = back.clip("a")
        assertEquals(what, was.startUs, now.startUs)
        assertEquals(what, was.durationUs, now.durationUs)
        val media = was.source!!
        val seen = now.source!!
        assertTrue(
            "$what: $media vs $seen",
            abs(media.inPointUs - seen.inPointUs) <= 50 &&
                abs(media.outPointUs - seen.outPointUs) <= 50,
        )
    }

    /** [assertBack], and a speed change on the picture still takes its sound along. */
    private fun assertBackInStep(old: Project, back: Project, what: String) {
        assertBack(old, back, what)
        val slow = Speed(rate = 0.25)
        assertEquals(what, slow, SetSpeed("a", slow).apply(back).clip("s").speed)
    }

    @Test
    fun aLongClipTrimmedToASliverGetsItsMediaBack() {
        forWholeFiles(20, 600, 3_600) { sped, file ->
            val old = sped.clip("a")
            for ((edge, oldUs, inwards) in old.edges()) {
                for (piece in pieces) {
                    val cutUs = oldUs + inwards * (old.durationUs - piece)
                    val back = sped.trim(edge, cutUs).trim(edge, oldUs)
                    assertBackInStep(sped, back, "$file, $edge in to $piece us")
                }
            }
        }
    }

    @Test
    fun aLongClipTrimmedToAPieceOfItsMiddleGetsItsMediaBack() {
        forWholeFiles(20, 600, 3_600) { sped, file ->
            val old = sped.clip("a")
            for (percent in listOf(30, 60)) {
                for (piece in pieces) {
                    val fromUs = old.startUs + old.durationUs * percent / 100
                    val back = sped.trim(Edge.Start, fromUs)
                        .trim(Edge.End, fromUs + piece)
                        .trim(Edge.Start, old.startUs)
                        .trim(Edge.End, old.endUs)
                    assertBackInStep(sped, back, "$file, $piece us from $percent %")
                }
            }
        }
    }

    @Test
    fun aClipTrimmedInAndOutOverAndOverGetsItsMediaBack() {
        forWholeFiles(5, 20, 600) { sped, file ->
            val old = sped.clip("a")
            for ((edge, oldUs, inwards) in old.edges()) {
                val sliverUs = oldUs + inwards * (old.durationUs - pieces.first())
                val middleUs = oldUs + inwards * old.durationUs / 2
                var trimmed = sped
                repeat(5) { trimmed = trimmed.trim(edge, sliverUs).trim(edge, middleUs) }
                val back = trimmed.trim(edge, sliverUs).trim(edge, oldUs)
                assertBackInStep(sped, back, "$file, $edge in and out")
            }
        }
    }

    @Test
    fun aClipThatOutgrewItsRampGetsItsMediaBack() {
        val fileUs = 20 * sec + 23_757
        val part = MediaRef("v", 8 * sec, 13 * sec)
        for (picked in everyRamp) {
            for (reverse in forwardsAndReversed) {
                val speed = picked.copy(reverse = reverse)
                val ramped = SetSpeed("a", speed).apply(detached(project(part, fileUs)))
                // Where the file's ends play; a reversed clip plays its last moment first.
                val (startUs, endUs) = listOf(0L, fileUs)
                    .map { ramped.clip("a").timelineAt(it)!! }
                    .sorted()
                val grown = ramped.trim(Edge.Start, startUs).trim(Edge.End, endUs)
                val old = grown.clip("a")
                val media = old.source!!
                assertTrue("$speed: $media", media.inPointUs in 0..5)
                assertTrue("$speed: $media", media.outPointUs in fileUs - 5..fileUs)
                for ((edge, oldUs, inwards) in old.edges()) {
                    val what = "$speed, $edge"
                    val sliverUs = oldUs + inwards * (old.durationUs - pieces.first())
                    val back = grown.trim(edge, sliverUs).trim(edge, oldUs)
                    assertBack(grown, back, what)
                    assertInSync(back, what)
                    assertEquals(what, part, back.clip("s").source)
                }
            }
        }
    }

    /**
     * Slows a picture at [picture] and checks that its sound, as long and from the same start,
     * keeps [sound]: it plays something else.
     */
    private fun assertSoundKeepsItsSpeed(
        picture: Speed,
        sound: Speed,
        soundMedia: MediaRef = fiveSeconds,
    ) {
        val lengthUs = SpeedCurve.timelineDuration(picture, 5 * sec)
        assertEquals(lengthUs, SpeedCurve.timelineDuration(sound, 5 * sec))
        val apart = detached(project()).let {
            it.replaceClip(it.clip("a").copy(speed = picture, durationUs = lengthUs))
                .replaceClip(
                    it.clip("s")
                        .copy(speed = sound, durationUs = lengthUs, source = soundMedia),
                )
        }
        val edited = SetSpeed("a", Speed(rate = 0.25)).apply(apart)
        assertEquals("$picture and $sound, $soundMedia", sound, edited.clip("s").speed)
    }

    @Test
    fun aSoundThatPlaysSomethingElseIsNotInStep() {
        val hero = Speed(ramp = "hero")
        assertSoundKeepsItsSpeed(hero.copy(rampTo = 0.5), hero.copy(rampFrom = 0.5))
        val bullet = Speed(ramp = "bullet")
        assertSoundKeepsItsSpeed(bullet, bullet.copy(reverse = true))
        val double = Speed(rate = 2.0)
        assertSoundKeepsItsSpeed(double, double.copy(reverse = true))
        assertSoundKeepsItsSpeed(Speed(), Speed(), MediaRef("v", 41 * sec, 46 * sec))
    }
}
