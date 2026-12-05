package tech.idct.clipra.core.engine.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.CameraStep
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Correction
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.model.Stabilization
import tech.idct.clipra.core.model.edit.FreezeFrame
import tech.idct.clipra.core.model.edit.ReplaceMedia
import tech.idct.clipra.core.model.edit.SetStabilize
import kotlin.math.sin

/**
 * Which camera steps a clip is steadied over (#54), and a freeze frame's still (#318): it is
 * steadied over the part it was frozen from, so it looks as that part's last frame does.
 */
class CameraMotionTest {
    private val sec = 1_000_000L

    /** 10 s at 30 fps of a camera shaking sideways, 16:9. */
    private val motion = CameraMotion(
        16f / 9f,
        List(300) { i -> CameraStep(i * sec / 30, 0.02f * sin(0.9f * i), 0f, 0f, 1f) },
    )

    /** walk: 0-4 s playing media 1-5 s, steadied at 50. */
    private fun project(speed: Speed) = Project(
        id = "p",
        name = "Walk",
        media = listOf(MediaAsset("walk", "content://1", MediaKind.Video, durationUs = 10 * sec)),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip(
                        "walk",
                        ClipType.Video,
                        startUs = 0,
                        durationUs = 4 * sec,
                        source = MediaRef("walk", 1 * sec, 5 * sec),
                        speed = speed,
                        stabilize = Stabilization(50),
                    ),
                ),
            ),
        ),
    )

    /** walk frozen at 1 s for 2 s: the left part is "walk", the still "still". */
    private fun frozen(speed: Speed = Speed()): Project {
        val ids = ArrayDeque(listOf("walk-2", "still"))
        val freeze = FreezeFrame(
            "walk",
            atUs = 1 * sec,
            durationUs = 2 * sec,
            newId = { ids.removeFirst() },
        )
        return freeze.apply(project(speed))
    }

    private fun Project.clip(id: String) = findClip(id)!!.second

    @Test
    fun aStillIsSteadiedAsThePartItWasFrozenFrom() {
        for (speed in listOf(Speed(), Speed(reverse = true))) {
            val edited = frozen(speed)
            val left = edited.clip("walk")
            val still = edited.clip("still")

            assertEquals(motion.playedBy(left), motion.playedBy(still))
            assertEquals(motion.over(left), motion.over(still))
            // Only a shaky part needs a zoom, so a motion without shake can't pass.
            val steadied = motion.over(still)!!
            assertTrue("zoom ${steadied.zoom}", steadied.zoom > 1.05f)
            assertNotEquals(Correction.NONE, steadied.at(still.source!!.inPointUs))
        }
    }

    @Test
    fun aStillKeepsItsPartWhenStabilizeChanges() {
        val edited = frozen()
        val left = edited.clip("walk")

        // The Stabilize sheet's slider sends a new strength.
        val stronger = SetStabilize("still", Stabilization(70)).apply(edited)
        assertEquals(
            motion.over(left.copy(stabilize = Stabilization(70))),
            motion.over(stronger.clip("still")),
        )

        // Its switch turns it off and on again with the default.
        val off = SetStabilize("still", null).apply(edited)
        val on = SetStabilize("still", Stabilization()).apply(off)
        assertEquals(motion.over(left), motion.over(on.clip("still")))
    }

    @Test
    fun aReplacedStillIsSteadiedOverWhatItPlays() {
        // The same media: the clip plays its first 2 s now, not the frame.
        val replaced = ReplaceMedia("still", "walk").apply(frozen()).clip("still")

        val steps = motion.playedBy(replaced)

        assertEquals(motion.steps.filter { it.timeUs in 0..2 * sec }, steps)
        assertEquals(61, steps.size)
    }
}
