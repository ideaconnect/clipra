package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.model.Animation
import tech.idct.clipra.core.model.Animations
import tech.idct.clipra.core.model.Background
import tech.idct.clipra.core.model.CaptionSpec
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Easing
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.FrameRate
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Transform
import tech.idct.clipra.core.model.Transition
import tech.idct.clipra.core.model.Word

/**
 * Transitions beside an animating text (#515). The text renders as a piece per frame, and a
 * transition joins two clips of the project, not one piece of each. The tests read the moment a
 * side draws, as the text renderer is asked for it, not the piece's id.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ProjectRenderTextTransitionTest {
    /** The motion of the last animating text drawn. */
    private var drawnMotion: Animations.TextMotion? = null

    /** Whether the whole, still text was drawn. */
    private var drawnStill = false

    private val resolver = object : MediaResolver {
        override fun source(asset: MediaAsset): String = asset.uri

        override fun image(asset: MediaAsset): Bitmap = picture()

        override fun text(spec: TextSpec, card: Boolean, width: Int, height: Int): Bitmap {
            drawnStill = true
            return picture()
        }

        override fun animatedText(
            spec: TextSpec,
            card: Boolean,
            width: Int,
            height: Int,
            motion: Animations.TextMotion,
        ): Bitmap {
            drawnMotion = motion
            return picture()
        }
    }

    private val typedAndFaded = Animation(enter = "typewriter", exit = "fade")

    /** An In over the whole of a 3 s card. */
    private val typedThroughout = Animation(enter = "typewriter", enterUs = 3_000_000)

    @Test
    fun aTransitionDrawsAnAnimatingCardAtTheTimeHeldToItsClip() {
        val project = around(text("card", 3_000_000, typedAndFaded))
        assertSidesFollowTheirClips(project)

        val layer = timeline(project).layers.single()
        val before = layer.drawnAt(2_600_000).single() as LayerDraw.Joined
        assertEquals(Animations.TextMotion("typewriter", 0f, exit = false), motionDrawn(before.to))
        val after = layer.drawnAt(6_360_000).single() as LayerDraw.Joined
        assertEquals(Animations.TextMotion("fade", 1f, exit = true), motionDrawn(after.from))
    }

    @Test
    fun outsideItsTransitionsAFrameDrawsTheOneClipOnScreen() {
        val project = around(text("card", 3_000_000, typedAndFaded))
        val timeline = timeline(project)
        val layer = timeline.layers.single()
        val outside = timeline.frames().filter { timeUs ->
            project.transitions.none { timeUs in windowOf(it) }
        }
        // 9 s at 25 fps, less 20 frames for each transition.
        assertEquals(185, outside.size)
        for (timeUs in outside) {
            val onScreen = layer.clips.single { it.isActiveAt(timeUs) }
            assertEquals(listOf(LayerDraw.Alone(onScreen)), layer.drawnAt(timeUs))
        }
    }

    @Test
    fun aCardThatAnimatesThroughoutKeepsBothTransitions() {
        val layer = timeline(around(text("card", 3_000_000, typedThroughout))).layers.single()
        assertEquals(listOf(2_600_000L, 5_600_000L), layer.transitions.map { it.startUs })
        // Past its end the card shows its whole text.
        for (timeUs in 6_000_000L until 6_400_000L step 40_000) {
            val joined = layer.drawnAt(timeUs).single() as LayerDraw.Joined
            assertNull("at $timeUs", motionDrawn(joined.from))
        }
    }

    @Test
    fun aShortCardWithInAndOutAtTheirDefaultLengthsKeepsBothTransitions() {
        // 0.6 s each way, so a 1.2 s card has no still part.
        val card = text("card", 3_000_000, typedAndFaded, durationUs = 1_200_000)
        val layer = timeline(around(card)).layers.single()
        assertEquals(listOf(2_600_000L, 3_800_000L), layer.transitions.map { it.startUs })
    }

    @Test
    fun twoAnimatingTitlesThatMeetEachDrawTheirOwnMoment() {
        val second = Animation(enter = "pop", exit = "slide")
        assertSidesFollowTheirClips(
            project(
                text("first", 0, typedAndFaded, type = ClipType.Text),
                text("second", 3_000_000, second, type = ClipType.Text),
            ),
        )
    }

    @Test
    fun theBlurFillsCrossFadeAroundACardThatAnimatesThroughout() {
        val timeline = timeline(
            around(text("card", 3_000_000, typedThroughout))
                .copy(format = Format(frameRate = FrameRate.Fps25, background = Background.Blur)),
        )
        for (timeUs in timeline.frames()) {
            // Only the photos fill: the one on screen, or a transition's by its progress.
            val expected = when {
                timeUs in 2_600_000 until 3_400_000 ->
                    listOf("a" to 1 - (timeUs - 2_600_000) / 800_000f)

                timeUs in 5_600_000 until 6_400_000 ->
                    listOf("c" to (timeUs - 5_600_000) / 800_000f)

                timeUs < 3_000_000 -> listOf("a" to 1f)

                timeUs >= 6_000_000 -> listOf("c" to 1f)

                else -> emptyList()
            }.filter { it.second > 0f }
            val fills = BlurredFill.at(timeline, timeUs).map { it.clip.id to it.share }
            assertEquals("at $timeUs", expected, fills)
        }
    }

    @Test
    fun aGestureReachesEveryPieceOfItsClip() {
        val words = listOf(Word("Day", 200_000, 500_000), Word("two", 500_000, 900_000))
        val caption =
            Clip("words", ClipType.Caption, 3_000_000, 1_000_000, caption = CaptionSpec(words))
        val project = project(text("card", 0, typedAndFaded), caption)
            .copy(transitions = emptyList())
        val (card, spoken) = timeline(project).layers.single().clips
            .partition { it.id.startsWith("card") }
        val dragged = Transform(x = 0.25f, y = -0.1f, scale = 1.5f)
        val live = LiveEdits().apply {
            setTransform("card", dragged)
            setOpacity("card", 0.25f)
            setTransform("words", dragged)
        }
        // 15 pieces in, the still text, 15 out and the end.
        assertEquals(32, card.size)
        for (piece in card) {
            assertEquals(piece.id, dragged, piece.drawnMotionAt(piece.startUs, live).transform)
            assertEquals(piece.id, 0.25f, piece.drawnOpacityAt(piece.startUs, live), 0f)
        }
        // Before the first word, and one for each.
        assertEquals(3, spoken.size)
        for (piece in spoken) {
            assertEquals(piece.id, dragged, piece.drawnMotionAt(piece.startUs, live).transform)
        }
    }

    /**
     * Checks every frame of every transition of [project]: the transition alone, and each text
     * side at the moment of its clip's animation, the time held to the clip.
     */
    private fun assertSidesFollowTheirClips(project: Project) {
        val timeline = timeline(project)
        val layer = timeline.layers.single()
        val clips = project.layers.single().clips
        for (transition in project.transitions) {
            val from = clips.single { it.endUs == transition.cutTimeUs }
            val to = clips.single { it.startUs == transition.cutTimeUs }
            val frames = timeline.frames().filter { it in windowOf(transition) }
            assertEquals(20, frames.size)
            for (timeUs in frames) {
                val drawn = layer.drawnAt(timeUs)
                assertTrue("at $timeUs: $drawn", drawn.singleOrNull() is LayerDraw.Joined)
                val joined = drawn.single() as LayerDraw.Joined
                for ((clip, side) in listOf(from to joined.from, to to joined.to)) {
                    assertTrue("${side.id} at $timeUs", side.id.startsWith(clip.id))
                    if (clip.text == null) continue
                    val held = (timeUs - clip.startUs).coerceIn(0, clip.durationUs)
                    assertEquals(
                        "${clip.id} at $timeUs",
                        Animations.textMotion(clip.animation, held, clip.durationUs),
                        motionDrawn(side),
                    )
                }
            }
        }
    }

    /** The moment of its animation [side] draws its text at; null for the whole, still text. */
    private fun motionDrawn(side: RenderClip): Animations.TextMotion? {
        drawnMotion = null
        drawnStill = false
        checkNotNull((side.source as RenderSource.Drawn).use { it.width })
        // The one or the other, never both or neither.
        assertEquals(drawnMotion == null, drawnStill)
        return drawnMotion
    }

    private fun timeline(project: Project) = ProjectRender.timeline(project, resolver)

    /** The times of the timeline's frames. */
    private fun RenderTimeline.frames() = (0 until durationUs step 1_000_000L / frameRate).toList()

    private fun windowOf(transition: Transition) = transition.cutTimeUs.let {
        it - transition.durationUs / 2 until it + transition.durationUs / 2
    }

    private fun picture() = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)

    private fun photo(id: String, startUs: Long) =
        Clip(id, ClipType.Photo, startUs, 3_000_000, MediaRef("p", 0, 0))

    private fun text(
        id: String,
        startUs: Long,
        animation: Animation,
        durationUs: Long = 3_000_000,
        type: ClipType = ClipType.TextCard,
    ) = Clip(id, type, startUs, durationUs, text = TextSpec("Day two"), animation = animation)

    /** A photo, [card] and a photo. */
    private fun around(card: Clip) = project(photo("a", 0), card, photo("c", card.endUs))

    /** [clips] on one layer at 25 fps, with a linear 0.8 s dissolve on each cut. */
    private fun project(vararg clips: Clip) = Project(
        id = "p",
        name = "Titles",
        format = Format(frameRate = FrameRate.Fps25),
        media = listOf(MediaAsset("p", "content://media/1", MediaKind.Photo)),
        layers = listOf(Layer("L1", clips = clips.toList())),
        transitions = clips.dropLast(1).map {
            Transition("after-${it.id}", "L1", it.endUs, "dissolve", 800_000, Easing.Linear)
        },
    )
}
