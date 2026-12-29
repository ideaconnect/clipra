package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.idct.clipra.core.model.Animation
import tech.idct.clipra.core.model.Animations
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Easing
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.TextColors
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Transition

/**
 * An animating text card between two photos, with a dissolve on both cuts (#515). Every frame of
 * each dissolve, drawn in order by one compositor as playback and export draw them, is the same
 * dissolve between the photo and the card as the text renderer draws it at that moment. Both are
 * drawn on this device with its fonts and GPU, so there is no golden.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class TextTransitionRenderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val spec = TextSpec(
        "Day two",
        size = 0.1f,
        color = TextColors.WHITE,
        background = TextColors.BLACK,
    )
    private val first = GoldenScenes.sunset(WIDTH, HEIGHT)
    private val last = GoldenScenes.tram(WIDTH, HEIGHT)

    private val resolver = object : MediaResolver {
        override fun source(asset: MediaAsset): String = asset.uri

        override val keepsPictures = true

        override fun image(asset: MediaAsset): Bitmap = if (asset.id == "first") first else last

        override fun text(spec: TextSpec, card: Boolean, width: Int, height: Int): Bitmap =
            TextRenderer.render(context, spec, card, width, height)

        override fun animatedText(
            spec: TextSpec,
            card: Boolean,
            width: Int,
            height: Int,
            motion: Animations.TextMotion,
        ): Bitmap = TextRenderer.render(context, spec, card, width, height, motion)
    }

    @Test
    fun anAnimatingCardDissolvesAsTheTextRendererDrawsIt() {
        // A way out shorter than the second half of a dissolve, and an In of the whole card.
        val animations = listOf(
            Animation(enter = "typewriter", exit = "pop", exitUs = 100_000),
            Animation(enter = "typewriter", enterUs = CARD_US),
        )
        val off = animations.flatMap { framesOff(it) }
        assertTrue("frames off: $off", off.isEmpty())
    }

    /** The frames of the two dissolves that don't match, with the share of pixels that do. */
    private fun framesOff(animation: Animation): List<String> {
        val timeline = ProjectRender.timeline(project(animation), resolver, WIDTH, HEIGHT)
        // 0.8 s at 30 fps, around the cuts at 3 and 6 s: 24 frames each.
        val frames = (78L until 102) + (168L until 192)
        val times = frames.map { it * 1_000_000 / 30 }
        // Drawn before the compositor under test has its GL context.
        val expected = times.map { dissolve(animation, it) }
        val drawn = played(timeline, times)
        return frames.indices.mapNotNull { i ->
            val share = Offscreen.match(expected[i], drawn[i], 8)
            // 25, 50 and 75% of each dissolve.
            if (i % 24 == 6 || i % 24 == 12 || i % 24 == 18) {
                Log.i(TAG, "$animation at ${times[i]}: ${"%.4f".format(share)} of pixels match")
            }
            "${times[i]} (${"%.4f".format(share)})".takeIf { share < 0.999 }
        }
    }

    /**
     * The frame at [timeUs] of one of the dissolves, made of two plain pictures: a photo and the
     * card as the text renderer draws it, the time held to the card's clip.
     */
    private fun dissolve(animation: Animation, timeUs: Long): Bitmap {
        val into = timeUs < CARD_START_US + CARD_US / 2
        val cutUs = if (into) CARD_START_US else CARD_START_US + CARD_US
        val held = (timeUs - CARD_START_US).coerceIn(0, CARD_US)
        val motion = Animations.textMotion(animation, held, CARD_US)
        val card = TextRenderer.render(context, spec, true, WIDTH, HEIGHT, motion)
        val (from, to) = if (into) first to card else card to last
        val layer = RenderLayer(
            clips = listOf(
                RenderClip("from", cutUs - 3_000_000, 3_000_000, RenderSource.Image(from)),
                RenderClip("to", cutUs, 3_000_000, RenderSource.Image(to)),
            ),
            transitions = listOf(
                RenderTransition(
                    "from",
                    "to",
                    cutUs - DISSOLVE_US / 2,
                    DISSOLVE_US,
                    "dissolve",
                    Easing.Linear,
                ),
            ),
        )
        val pictures =
            RenderTimeline(WIDTH, HEIGHT, 30, 9_000_000, Color.BLACK, layers = listOf(layer))
        return Offscreen.render(context, pictures, timeUs)
    }

    /** The frames of [timeline] at [times], drawn in order by one compositor. */
    private fun played(timeline: RenderTimeline, times: List<Long>): List<Bitmap> {
        val display = GlUtil.getDefaultEglDisplay()
        val eglContext = GlUtil.createEglContext(display)
        GlUtil.createFocusedPlaceholderEglSurface(eglContext, display)
        val program = LayerCompositor(timeline).toGlShaderProgram(context, false)
            as BaseGlShaderProgram
        val texture = GlUtil.createTexture(WIDTH, HEIGHT, false)
        val fbo = GlUtil.createFboForTexture(texture)
        try {
            program.configure(16, 16)
            return times.map { timeUs ->
                GlUtil.focusFramebufferUsingCurrentContext(fbo, WIDTH, HEIGHT)
                program.drawFrame(0, timeUs)
                ReadBack(WIDTH, HEIGHT).bitmap()
            }
        } finally {
            program.release()
            GlUtil.deleteFbo(fbo)
            GlUtil.deleteTexture(texture)
            GlUtil.destroyEglContext(display, eglContext)
        }
    }

    /** A photo, the card and a photo, 3 s each, with a linear dissolve on both cuts. */
    private fun project(animation: Animation) = Project(
        id = "titles",
        name = "Titles",
        format = Format(),
        media = listOf("first", "last").map { MediaAsset(it, "content://$it", MediaKind.Photo) },
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip("a", ClipType.Photo, 0, 3_000_000, MediaRef("first", 0, 0)),
                    Clip(
                        "card",
                        ClipType.TextCard,
                        CARD_START_US,
                        CARD_US,
                        text = spec,
                        animation = animation,
                    ),
                    Clip("c", ClipType.Photo, 6_000_000, 3_000_000, MediaRef("last", 0, 0)),
                ),
            ),
        ),
        transitions = listOf(3_000_000L, 6_000_000L).map {
            Transition("at$it", "L1", it, "dissolve", DISSOLVE_US, Easing.Linear)
        },
    )

    private companion object {
        const val TAG = "TextTransition"
        const val WIDTH = 270
        const val HEIGHT = 480
        const val CARD_START_US = 3_000_000L
        const val CARD_US = 3_000_000L
        const val DISSOLVE_US = 800_000L
    }
}
