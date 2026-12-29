package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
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
import tech.idct.clipra.core.engine.media.CutoutMasks
import tech.idct.clipra.core.model.Behind
import tech.idct.clipra.core.model.BlendMode
import tech.idct.clipra.core.model.ChromaKey
import tech.idct.clipra.core.model.ColorGrade
import tech.idct.clipra.core.model.Correction
import tech.idct.clipra.core.model.Cutout
import tech.idct.clipra.core.model.Easing
import tech.idct.clipra.core.model.Effect
import tech.idct.clipra.core.model.Mask
import tech.idct.clipra.core.model.MaskShape
import tech.idct.clipra.core.model.Stabilized
import tech.idct.clipra.core.model.TextColors
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Transform
import tech.idct.clipra.core.model.Transitions
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import android.graphics.BlendMode as CanvasBlendMode

/**
 * Alpha in the compositor (#533). Android's bitmaps are premultiplied, so every texture that
 * holds a picture is too, from the upload to the canvas: soft edges and see-through pixels come
 * out as `Canvas` draws them, and white stays white through every pass that reads them. Every
 * reference is made on this device, so there is no golden.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class AlphaRenderTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    /** The rows of a test that came out further from their reference than they may. */
    private val off = mutableListOf<String>()

    private val plain = text("Lisbon")
    private val glow = text("Lisbon", effect = "glow")
    private val neon = text("Lisbon", effect = "neon")

    /** White letters with hard edges on nothing: a logo, as a photo clip. */
    private val logo = text("CLIPRA", size = 0.12f)

    /** A white photo whose alpha falls off softly from its middle to nothing. */
    private val soft = Bitmap.createBitmap(
        IntArray(WIDTH * HEIGHT) { i ->
            val away = hypot(i % WIDTH - WIDTH / 2f, i / WIDTH - HEIGHT / 2f) / (WIDTH / 2f)
            Color.argb((255 * (1 - away)).roundToInt().coerceIn(0, 255), 255, 255, 255)
        },
        WIDTH,
        HEIGHT,
        Bitmap.Config.ARGB_8888,
    )

    /** A grade that leaves white white and moves every other level. */
    private val grade = ColorGrade(contrast = 40f)

    @Test
    fun softPicturesLandAsCanvasDrawsThem() {
        for ((where, background) in BACKGROUNDS) {
            for ((name, picture) in listOf("text" to plain, "glow" to glow, "photo" to soft)) {
                row(
                    "$name on $where",
                    canvas(background, picture),
                    frame(clip(picture), background = background),
                    levels = SOFT_PICTURE_LEVELS,
                )
            }
            row(
                "glow at half opacity on $where",
                canvas(background, glow, Paint().apply { alpha = 128 }),
                frame(clip(glow).copy(opacity = 0.5f), background = background),
                levels = SOFT_PICTURE_LEVELS,
            )
        }
        assertAllRows()
    }

    @Test
    fun whiteStaysWhiteThroughTheFilters() {
        val blur = listOf(Effect("blur", 1f))
        val softMask = Mask(
            MaskShape.Oval,
            feather = 0.3f,
            x = 0.5f,
            y = 0.5f,
            width = 0.5f,
            height = 0.2f,
            effect = "blur",
        )
        white("blur", clip(logo).copy(effects = blur))
        white("blur in a soft mask", clip(logo).copy(effects = blur, mask = softMask))
        white(
            "mono, turned and larger",
            clip(logo).copy(
                effects = listOf(Effect("mono", 1f)),
                transform = Transform(rotation = 20f, scale = 1.5f),
            ),
        )
        assertAllRows()
    }

    @Test
    fun whiteStaysWhiteBehindACutOutPerson() {
        val file = File(context.cacheDir, "alpha-render-test.masks").apply { delete() }
        CutoutMasks.Writer(file).apply {
            add(0, ByteArray(CutoutMasks.SIZE * CutoutMasks.SIZE))
            finish()
        }
        val nobody = CutoutMasks.open(file)!!
        val cutout = RenderCutout(Cutout(Behind.Blur), nobody)
        white("blur behind, nobody in the masks", clip(logo).copy(cutout = cutout))
        assertAllRows()
    }

    @Test
    fun whiteStaysWhiteThroughASoftPhotosLook() {
        white("grade", clip(soft).copy(color = grade))
        white("chroma key", clip(soft).copy(cutout = keyed()))
        white(
            "steadied",
            clip(soft).copy(
                stabilized = Stabilized(
                    listOf(0L),
                    listOf(Correction(0.04f, 0.03f, 0.1f, 1f)),
                    zoom = 1.25f,
                ),
            ),
        )
        // Half as large, so the fill shows round it.
        val small = clip(soft).copy(transform = Transform(scale = 0.5f), fills = true)
        row(
            "Blur background",
            solid(Color.WHITE),
            Offscreen.render(context, timeline(small).copy(blurredFill = true), TIME_US),
            levels = 1,
        )
        assertAllRows()
    }

    @Test
    fun whiteStaysWhiteUnderMultiply() {
        val multiplied = clip(plain).copy(blend = BlendMode.Multiply)
        white("multiply", multiplied)
        white("multiply at half opacity", multiplied.copy(opacity = 0.5f))
        assertAllRows()
    }

    @Test
    fun whiteStaysWhiteAcrossTransitions() {
        val other = text("Porto", size = 0.14f)
        // These three darken or colour on purpose.
        val types = Transitions.all - setOf("fade-black", "cube", "glitch")
        for (type in types) {
            val timeline = joined(plain, other, type, Color.WHITE)
            for (progress in PROGRESS) {
                row(
                    "$type at $progress",
                    solid(Color.WHITE),
                    Offscreen.render(context, timeline, at(progress)),
                    levels = 1,
                )
            }
        }
        assertAllRows()
    }

    @Test
    fun aSoftPhotoComesOutNoBrighterThanCanvasDrawsIt() {
        val expected = canvas(Color.BLACK, soft)
        fun over(name: String, clip: RenderClip, live: LiveEdits? = null) {
            val timeline = timeline(clip, background = Color.BLACK)
            val actual = if (live == null) {
                Offscreen.render(context, timeline, TIME_US)
            } else {
                previewed(timeline, live)
            }
            row(name, expected, actual, levels = 1)
        }
        val graded = clip(soft).copy(color = grade)
        over("grade", graded)
        over(
            "before and after split",
            graded,
            LiveEdits().apply { setSplit(graded.clipId, 0.5f) },
        )
        over("chroma key", clip(soft).copy(cutout = keyed()))
        assertAllRows()
    }

    @Test
    fun aHalfFadedAdjustmentLeavesGreyGrey() {
        val grey = Color.rgb(128, 128, 128)
        val adjustment = RenderClip(
            "adjustment",
            0,
            DURATION_US,
            RenderSource.Adjustment,
            effects = listOf(Effect("mono", 1f)),
            opacity = 0.5f,
        )
        row("mono", solid(grey), frame(adjustment, background = grey), levels = 1)
        assertAllRows()
    }

    @Test
    fun filtersBlendModesAndDissolvesComeOutAsCanvasDrawsThem() {
        // Matte as `Canvas` applies it: straight colours, offsets in levels.
        val m = FilterRecipes.of("matte")!!.matrix.toGl()
        val matte = FloatArray(20).also {
            for (row in 0 until 3) {
                for (column in 0 until 3) it[row * 5 + column] = m[column * 4 + row]
                it[row * 5 + 4] = m[12 + row] * 255
            }
            it[18] = 1f
        }
        for ((where, background) in BACKGROUNDS) {
            row(
                "glow through Matte on $where",
                canvas(
                    background,
                    glow,
                    Paint().apply { colorFilter = ColorMatrixColorFilter(matte) },
                ),
                frame(
                    clip(glow).copy(effects = listOf(Effect("matte", 1f))),
                    background = background,
                ),
                levels = FILTER_BLEND_LEVELS,
            )
            row(
                "glow with Hard light on $where",
                canvas(background, glow, Paint().apply { blendMode = CanvasBlendMode.HARD_LIGHT }),
                frame(clip(glow).copy(blend = BlendMode.HardLight), background = background),
                levels = FILTER_BLEND_LEVELS,
            )
            val dissolve = joined(glow, neon, "dissolve", background)
            for (progress in PROGRESS) {
                // Each at its share, added up.
                val both = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
                Canvas(both).apply {
                    val from = Paint().apply { alpha = (255 * (1 - progress)).roundToInt() }
                    val to = Paint().apply {
                        alpha = (255 * progress).roundToInt()
                        blendMode = CanvasBlendMode.PLUS
                    }
                    drawBitmap(glow, 0f, 0f, from)
                    drawBitmap(neon, 0f, 0f, to)
                }
                row(
                    "dissolve at $progress on $where",
                    canvas(background, both),
                    Offscreen.render(context, dissolve, at(progress)),
                    levels = FILTER_BLEND_LEVELS,
                )
            }
        }
        assertAllRows()
    }

    @Test
    fun everyFilterLeavesTheAlphaOfASeeThroughPhoto() {
        val seeThrough = solid(SEE_THROUGH_WHITE)
        for (type in FilterRecipes.types) {
            val filter = listOf(Effect(type, 1f))
            val opaque = frame(
                clip(solid(Color.WHITE)).copy(effects = filter),
                background = Color.BLACK,
            )
            row(
                type,
                canvas(Color.BLACK, opaque, Paint().apply { alpha = 128 }),
                frame(clip(seeThrough).copy(effects = filter), background = Color.BLACK),
                levels = 3,
            )
        }
        assertAllRows()
    }

    @Test
    fun whatIsBehindACutOutLeavesTheAlphaOfASeeThroughPhoto() {
        val seeThrough = clip(solid(SEE_THROUGH_WHITE))
        for (behind in listOf(Behind.Color, Behind.Blur)) {
            val cutout = Cutout(behind, color = TextColors.WHITE, key = ChromaKey())
            row(
                "behind: $behind",
                solid(HALF_GREY),
                frame(
                    seeThrough.copy(cutout = RenderCutout(cutout, null)),
                    background = Color.BLACK,
                ),
                levels = 1,
            )
        }
        assertAllRows()
    }

    @Test
    fun fadedClipsStayFadedInATransition() {
        val white = solid(Color.WHITE)
        val whole = joined(white, white, "wipe-left", Color.BLACK)
        val layer = whole.layers.single()
        val faded = whole.copy(
            layers = listOf(layer.copy(clips = layer.clips.map { it.copy(opacity = 0.5f) })),
        )
        row(
            "faded",
            solid(HALF_GREY),
            Offscreen.render(context, faded, at(0.5f)),
            levels = 1,
        )
        assertAllRows()
    }

    private fun text(words: String, size: Float = 0.1f, effect: String? = null): Bitmap =
        TextRenderer.render(
            context,
            TextSpec(words, size = size, color = TextColors.WHITE, effect = effect),
            false,
            WIDTH,
            HEIGHT,
        )

    private fun keyed() = RenderCutout(Cutout(key = ChromaKey()), null)

    private fun clip(picture: Bitmap) =
        RenderClip("picture", 0, DURATION_US, RenderSource.Image(picture))

    private fun timeline(clip: RenderClip, background: Int = Color.WHITE) = RenderTimeline(
        WIDTH,
        HEIGHT,
        30,
        DURATION_US,
        background,
        listOf(RenderLayer(listOf(clip))),
    )

    private fun frame(clip: RenderClip, background: Int = Color.WHITE): Bitmap =
        Offscreen.render(context, timeline(clip, background), TIME_US)

    /** [from] then [to], joined by the transition [type] around [CUT_US]. */
    private fun joined(from: Bitmap, to: Bitmap, type: String, background: Int) = RenderTimeline(
        WIDTH,
        HEIGHT,
        30,
        2 * CUT_US,
        background,
        listOf(
            RenderLayer(
                clips = listOf(
                    RenderClip("from", 0, CUT_US, RenderSource.Image(from)),
                    RenderClip("to", CUT_US, CUT_US, RenderSource.Image(to)),
                ),
                transitions = listOf(
                    RenderTransition(
                        "from",
                        "to",
                        CUT_US - TRANSITION_US / 2,
                        TRANSITION_US,
                        type,
                        Easing.Linear,
                    ),
                ),
            ),
        ),
    )

    /** The time [progress] of the way through [joined]'s transition. */
    private fun at(progress: Float): Long =
        CUT_US - TRANSITION_US / 2 + (TRANSITION_US * progress).toLong()

    /** The frame of [timeline] with [live] values, as the preview draws it. */
    private fun previewed(timeline: RenderTimeline, live: LiveEdits): Bitmap {
        val display = GlUtil.getDefaultEglDisplay()
        val eglContext = GlUtil.createEglContext(display)
        GlUtil.createFocusedPlaceholderEglSurface(eglContext, display)
        val program = LayerCompositor(timeline, live = live).toGlShaderProgram(context, false)
            as BaseGlShaderProgram
        val texture = GlUtil.createTexture(WIDTH, HEIGHT, false)
        val fbo = GlUtil.createFboForTexture(texture)
        try {
            program.configure(16, 16)
            GlUtil.focusFramebufferUsingCurrentContext(fbo, WIDTH, HEIGHT)
            program.drawFrame(0, TIME_US)
            return ReadBack(WIDTH, HEIGHT).bitmap()
        } finally {
            program.release()
            GlUtil.deleteFbo(fbo)
            GlUtil.deleteTexture(texture)
            GlUtil.destroyEglContext(display, eglContext)
        }
    }

    private fun solid(color: Int): Bitmap =
        Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    /** [picture], as large as the frame, as `Canvas` draws it on [background]. */
    private fun canvas(background: Int, picture: Bitmap, paint: Paint? = null): Bitmap =
        solid(background).also { Canvas(it).drawBitmap(picture, 0f, 0f, paint) }

    /** [clip] over white stays white. */
    private fun white(name: String, clip: RenderClip) =
        row(name, solid(Color.WHITE), frame(clip), levels = 1)

    /** Notes [name] when a channel of [actual] is more than [levels] off [expected]. */
    private fun row(name: String, expected: Bitmap, actual: Bitmap, levels: Int) {
        val a = pixels(expected)
        val b = pixels(actual)
        var worst = 0
        var over = 0
        for (i in a.indices) {
            val gap = maxOf(
                abs(Color.red(a[i]) - Color.red(b[i])),
                abs(Color.green(a[i]) - Color.green(b[i])),
                abs(Color.blue(a[i]) - Color.blue(b[i])),
            )
            worst = maxOf(worst, gap)
            if (gap > levels) over++
        }
        Log.i(TAG, "$name: $worst levels, $over pixels over $levels")
        if (over > 0) off += "$name: $worst levels, $over pixels over $levels"
    }

    private fun assertAllRows() = assertTrue(off.joinToString("; "), off.isEmpty())

    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    private companion object {
        const val TAG = "AlphaRender"
        const val WIDTH = 360
        const val HEIGHT = 640
        const val DURATION_US = 1_000_000L
        const val TIME_US = 500_000L
        const val CUT_US = 1_000_000L
        const val TRANSITION_US = 800_000L
        val PROGRESS = listOf(0.25f, 0.5f, 0.75f)
        val BACKGROUNDS = listOf("white" to Color.WHITE, "black" to Color.BLACK)

        /** White at alpha 128, and how it looks over black. */
        val SEE_THROUGH_WHITE = Color.argb(128, 255, 255, 255)
        val HALF_GREY = Color.rgb(128, 128, 128)

        // The linear filter takes a little of the neighbouring pixel at every read, also where
        // a picture is drawn 1:1. That is 1 level per read on the emulators and up to about 3 on
        // a Galaxy S9, which is 6 and 10 off there in the two tests that use these limits. Each
        // limit is about 1.7 times the S9's worst.

        /** For [softPicturesLandAsCanvasDrawsThem]. */
        const val SOFT_PICTURE_LEVELS = 10

        /** For [filtersBlendModesAndDissolvesComeOutAsCanvasDrawsThem]. */
        const val FILTER_BLEND_LEVELS = 17
    }
}
