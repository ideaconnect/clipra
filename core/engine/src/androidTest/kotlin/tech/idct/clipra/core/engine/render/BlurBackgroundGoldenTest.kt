package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.idct.clipra.core.model.Background
import tech.idct.clipra.core.model.ChromaKey
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Cutout
import tech.idct.clipra.core.model.Easing
import tech.idct.clipra.core.model.Fit
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.Keyframed
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.Layout
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Transform
import tech.idct.clipra.core.model.Transition
import java.io.File
import kotlin.math.abs

/**
 * The Blur background (#334) on the GPU: behind a picture that doesn't cover the frame, the
 * picture itself, scaled to cover the frame and blurred, at the output size and a preview's
 * alike, and in a mosaic cell its cell only. Ported from clipra-desktop's
 * `tests/blur_background.rs` with its numbers, plus a dissolve, a half-transparent picture and a
 * video. Projects go through [ProjectRender], as the preview and the export build them.
 */
@RunWith(AndroidJUnit4::class)
class BlurBackgroundGoldenTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    /** A 16:9 picture, red on its left half and blue on its right. */
    private fun wide(): Bitmap = picture { x, _ -> if (x < 160) RED else BLUE }

    /**
     * A 16:9 picture in quarters: top left red, top right green, bottom left blue, bottom right
     * yellow. Unlike [wide], it tells a mirror from a half turn.
     */
    private fun quartered(): Bitmap = picture { x, y ->
        when {
            x < 160 && y < 90 -> RED
            y < 90 -> GREEN
            x < 160 -> BLUE
            else -> YELLOW
        }
    }

    private fun picture(colour: (Int, Int) -> Int): Bitmap {
        val pixels = IntArray(320 * 180) { colour(it % 320, it / 320) }
        return Bitmap.createBitmap(pixels, 320, 180, Bitmap.Config.ARGB_8888)
    }

    /** Every photo is [picture]; video assets play [video]. */
    private class Resolver(
        private val picture: (MediaAsset) -> Bitmap,
        private val video: String? = null,
    ) : MediaResolver {
        override fun source(asset: MediaAsset): String? =
            if (asset.kind == MediaKind.Photo) asset.uri else video

        override val keepsPictures = true

        override fun image(asset: MediaAsset): Bitmap = picture(asset)

        override fun text(spec: TextSpec, card: Boolean, width: Int, height: Int): Bitmap? = null
    }

    /**
     * A 9:16 HD project (720 × 1280) on [background] with the photo on L1 for a second, shown
     * whole unless [transform] says otherwise, in mosaic cell [cell] when there is one.
     */
    private fun project(
        background: Background,
        layout: Layout = Layout.Single,
        cell: Int? = null,
        transform: Transform = Transform(fit = Fit.Fit),
        opacity: Float = 1f,
    ) = Project(
        id = "blur",
        name = "Blur",
        format = Format(background = background, layout = layout, resolution = Resolution.HD),
        media = listOf(MediaAsset("wide", "file://wide", MediaKind.Photo)),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip(
                        "photo",
                        ClipType.Photo,
                        0,
                        1_000_000,
                        MediaRef("wide", 0, 0),
                        transform = Keyframed(transform),
                        opacity = Keyframed(opacity),
                        cell = cell,
                    ),
                ),
            ),
        ),
    )

    /** [project] drawn at [width] × [height], as the preview draws it at its panel's size. */
    private fun drawn(
        project: Project,
        width: Int,
        height: Int,
        picture: Bitmap = wide(),
    ): RenderTimeline = ProjectRender.timeline(project, Resolver({ picture }), width, height, 30)

    private fun render(timeline: RenderTimeline, timeUs: Long = 500_000): Bitmap =
        Offscreen.render(context, timeline, timeUs)

    @Test
    fun aBlurProjectFillsAroundAPictureWithItBlurred() {
        val blur = project(Background.Blur)
        // At the output size (the export's) and at a preview panel's.
        val output = drawn(blur, 720, 1280)
        assertTrue(output.blurredFill)
        for ((what, frame) in listOf(
            "output size" to render(output),
            "preview size" to render(drawn(blur, 270, 480)),
        )) {
            checkPicture(what, frame, TOP, BOTTOM)
            checkFill(what, frame, TOP, BOTTOM)
        }
        // Other backgrounds fill with their colour.
        for ((background, colour) in listOf(
            Background.Black to Color.BLACK,
            Background.White to Color.WHITE,
            Background.Yellow to 0xFFFFD23F.toInt(),
        )) {
            val frame = render(drawn(project(background), 270, 480))
            near("$background", frame.getPixel(30, 40), colour, 2)
            near("$background", frame.getPixel(240, 440), colour, 2)
        }
        // Nothing to blur (after the photo): the colour, black.
        val after = render(drawn(blur, 270, 480), 1_200_000)
        near("after the photo", after.getPixel(135, 240), Color.BLACK, 2)
    }

    /**
     * clipra-desktop#168: the fill follows the clip's own flip and turn, so it continues the
     * sharp picture instead of showing it upright and unmirrored underneath. Every point checked
     * is outside the sharp picture and at least 40 px from a line between two of its quarters,
     * so the blur does not reach it and the fill reads the quarter's colour.
     */
    @Test
    fun theFillFollowsTheClipsFlipAndTurn() {
        fun turned(rotation: Float, flipHorizontal: Boolean, flipVertical: Boolean): Bitmap {
            val transform = Transform(
                fit = Fit.Fit,
                rotation = rotation,
                flipHorizontal = flipHorizontal,
                flipVertical = flipVertical,
            )
            return render(
                drawn(project(Background.Blur, transform = transform), 270, 480, quartered()),
            )
        }

        var frame = turned(0f, true, false)
        near("flipped horizontally", frame.getPixel(34, 82), GREEN, 12)
        near("flipped horizontally", frame.getPixel(236, 82), RED, 12)
        near("flipped horizontally", frame.getPixel(34, 398), YELLOW, 12)
        near("flipped horizontally", frame.getPixel(236, 398), BLUE, 12)

        frame = turned(90f, false, false)
        near("turned 90", frame.getPixel(30, 120), BLUE, 12)
        near("turned 90", frame.getPixel(240, 120), RED, 12)
        near("turned 90", frame.getPixel(30, 360), YELLOW, 12)
        near("turned 90", frame.getPixel(240, 360), GREEN, 12)

        frame = turned(90f, true, false)
        near("flipped horizontally, turned 90", frame.getPixel(30, 120), YELLOW, 12)
        near("flipped horizontally, turned 90", frame.getPixel(240, 120), GREEN, 12)
        near("flipped horizontally, turned 90", frame.getPixel(30, 360), BLUE, 12)
        near("flipped horizontally, turned 90", frame.getPixel(240, 360), RED, 12)

        frame = turned(30f, false, false)
        near("turned 30", frame.getPixel(180, 82), RED, 12)
        for ((x, y) in listOf(0 to 0, 269 to 0, 0 to 479, 269 to 479)) {
            val pixel = frame.getPixel(x, y)
            assertTrue(
                "turned 30: corner ($x, $y) is black: ${rgb(pixel)}",
                Color.red(pixel) >= 100 || Color.green(pixel) >= 100 || Color.blue(pixel) >= 100,
            )
        }
    }

    /** A picture that covers the frame (Fill, the default) hides its fill: as on Black. */
    @Test
    fun aPictureThatCoversTheFrameDrawsAsOnBlack() {
        fun filled(background: Background) =
            render(drawn(project(background, transform = Transform()), 270, 480))
        assertSimilar("covered", filled(Background.Black), filled(Background.Blur), 0, 1.0)
    }

    /** A half-transparent picture covering the frame shows its fill through: unlike on Black. */
    @Test
    fun aHalfTransparentPictureShowsItsFillThrough() {
        fun faded(background: Background) =
            render(drawn(project(background, transform = Transform(), opacity = 0.5f), 270, 480))
        val black = faded(Background.Black)
        val blur = faded(Background.Blur)
        val matched = Offscreen.match(black, blur, 8)
        Log.i(TAG, "half transparent: ${"%.4f".format(matched)} of pixels as on Black")
        assertTrue("only ${"%.4f".format(matched)} of pixels differ from Black", matched < 0.05)
        // Over the red half: half the picture over half of its red fill, three quarters red.
        near("half transparent", blur.getPixel(30, 240), scaled(RED, 0.75f), 12)
        near("half transparent on Black", black.getPixel(30, 240), scaled(RED, 0.5f), 12)
    }

    /**
     * The fill is the clip's whole picture, through its look without the cutout: a chroma key
     * (#51) on the picture's blue keys out the sharp picture's right half, and the fill shows
     * through it there, blue, as it does above and below.
     */
    @Test
    fun aKeyedPictureFillsWithItsWholePicture() {
        val keyed = project(Background.Blur).let { project ->
            val layer = project.layers.single()
            val key = Cutout(key = ChromaKey(color = BLUE.toLong() and 0xFFFFFFFFL))
            project.copy(
                layers = listOf(layer.copy(clips = layer.clips.map { it.copy(cutout = key) })),
            )
        }
        val frame = render(drawn(keyed, 270, 480))
        val y = (480 * TOP / 2).toInt()
        near("the fill's left above", frame.getPixel(270 / 8, y), RED, 12)
        near("the fill's right above", frame.getPixel(270 * 7 / 8, y), BLUE, 12)
        // The keyed half of the sharp picture shows the fill through.
        near("through the keyed half", frame.getPixel(270 * 7 / 8, 240), BLUE, 12)
        near("the picture's left", frame.getPixel(270 / 8, 240), RED, 8)
    }

    /** In a mosaic cell the fill is the cell's own; an empty cell stays black. */
    @Test
    fun aMosaicCellFillsWithItsOwnPicture() {
        // Split 2 in 9:16: two cells, one over the other, each 9:8.
        val frame = render(drawn(project(Background.Blur, Layout.Split2, cell = 0), 360, 640))
        val topCell = Bitmap.createBitmap(frame, 0, 0, 360, 320)
        // The picture across the cell's width: 16:9 in 9:8.
        val top = 0.5f - (9f / 16) * (8f / 9) / 2
        checkPicture("top cell", topCell, top, 1 - top)
        checkFill("top cell", topCell, top, 1 - top)
        for ((x, y) in listOf(20 to 340, 180 to 480, 340 to 630)) {
            near("the empty cell", frame.getPixel(x, y), Color.BLACK, 2)
        }
        // The fill covers its cell, not the frame: below the picture (rows 59 to 261) the cell
        // shows the bottom quarters, which a fill drawn over the frame and cut to the cell
        // leaves out.
        val quarters = render(
            drawn(project(Background.Blur, Layout.Split2, cell = 0), 360, 640, quartered()),
        )
        near("the cell's fill above, left", quarters.getPixel(40, 30), RED, 12)
        near("the cell's fill above, right", quarters.getPixel(320, 30), GREEN, 12)
        near("the cell's fill below, left", quarters.getPixel(40, 295), BLUE, 12)
        near("the cell's fill below, right", quarters.getPixel(320, 295), YELLOW, 12)
    }

    /**
     * Across a dissolve the fills cross-fade by the progress: the incoming picture's over the
     * outgoing one's (clipra-desktop checks this in its frame plan only).
     */
    @Test
    fun theFillsCrossFadeAcrossADissolve() {
        val solid = { colour: Int -> picture { _, _ -> colour } }
        val clip = { id: String, start: Long ->
            Clip(
                id,
                ClipType.Photo,
                start,
                2_000_000,
                MediaRef(id, 0, 0),
                transform = Keyframed(Transform(fit = Fit.Fit)),
            )
        }
        val project = Project(
            id = "dissolve",
            name = "Dissolve",
            format = Format(background = Background.Blur, resolution = Resolution.HD),
            media = listOf("a", "b").map { MediaAsset(it, "file://$it", MediaKind.Photo) },
            layers = listOf(Layer("L1", clips = listOf(clip("a", 0), clip("b", 2_000_000)))),
            transitions = listOf(
                Transition("t", "L1", 2_000_000, "dissolve", 1_000_000, Easing.Linear),
            ),
        )
        val pictures = mapOf("a" to solid(RED), "b" to solid(BLUE))
        val timeline = ProjectRender.timeline(
            project,
            Resolver({ pictures.getValue(it.id) }),
            270,
            480,
            30,
        )
        // The dissolve runs from 1.5 s to 2.5 s.
        for ((timeUs, progress) in listOf(1_750_000L to 0.25f, 2_250_000L to 0.75f)) {
            val frame = render(timeline, timeUs)
            val expected = mix(RED, BLUE, progress)
            near("fill at $progress", frame.getPixel(135, (480 * TOP / 2).toInt()), expected, 12)
            near(
                "fill at $progress",
                frame.getPixel(30, (480 * (1 + BOTTOM) / 2).toInt()),
                expected,
                12,
            )
        }
    }

    /** A video's fill: the test video's quarters around and under the sharp picture. */
    @Test
    fun aVideoFillsAroundItself() {
        val video = File(context.cacheDir, "golden-quadrants.mp4")
        instrumentation.context.assets.open("golden/quadrants.mp4").use { input ->
            video.outputStream().use { input.copyTo(it) }
        }
        val asset = MediaAsset(
            "quadrants",
            "file://quadrants",
            MediaKind.Video,
            durationUs = 1_000_000,
            width = 320,
            height = 240,
        )
        val project = Project(
            id = "video",
            name = "Video",
            format = Format(background = Background.Blur, resolution = Resolution.HD),
            media = listOf(asset),
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        Clip(
                            "video",
                            ClipType.Video,
                            0,
                            1_000_000,
                            MediaRef(asset.id, 0, 1_000_000),
                            transform = Keyframed(Transform(fit = Fit.Fit)),
                        ),
                    ),
                ),
            ),
        )
        val resolver = Resolver({ error("no photos") }, video.path)
        val frame = render(ProjectRender.timeline(project, resolver, 270, 480, 30))
        // The 4:3 picture fits the width, from row 139 to 341; the fill shows the middle of the
        // picture scaled to cover the frame, its quarters meeting at (135, 240). Video is
        // compressed and subsampled, so colours differ a little more (TransformGoldenTest).
        near("the fill above, left", frame.getPixel(60, 60), Color.RED, 48)
        near("the fill above, right", frame.getPixel(210, 60), Color.GREEN, 48)
        near("the fill below, left", frame.getPixel(60, 420), Color.BLUE, 48)
        near("the fill below, right", frame.getPixel(210, 420), Color.WHITE, 48)
    }

    /** The picture's own colours, sharp either side of its middle, between [top] and [bottom]. */
    private fun pictureColours(frame: Bitmap, top: Float, bottom: Float): Pair<Int, Int> {
        val y = (frame.height * (top + bottom) / 2).toInt()
        val margin = frame.width / 40
        return frame.getPixel(frame.width / 2 - margin, y) to
            frame.getPixel(frame.width / 2 + margin, y)
    }

    /**
     * The picture fits the width of a 9:16 frame, so it is letterboxed between [top] and
     * [bottom] (fractions of the frame's height): above and below it, the fill is the picture's
     * red on the left and its blue on the right, mixed in the middle.
     */
    private fun checkFill(what: String, frame: Bitmap, top: Float, bottom: Float) {
        val (red, blue) = pictureColours(frame, top, bottom)
        val width = frame.width
        for (y in listOf(frame.height * top / 2, frame.height * (1 + bottom) / 2).map {
            it.toInt()
        }) {
            near("$what: the fill's left at row $y", frame.getPixel(width / 8, y), red, 12)
            near("$what: the fill's right at row $y", frame.getPixel(width * 7 / 8, y), blue, 12)
            // Blurred: red and blue mix where they meet.
            val middle = frame.getPixel(width / 2, y)
            assertTrue(
                "$what: the fill's middle at row $y is ${rgb(middle)}, not a mix",
                Color.red(middle) in 70 until 190 && Color.blue(middle) in 70 until 190,
            )
            // Still mixed a twenty-seventh of the width from the middle (about three quarters of
            // the blur's deviation), where the small texture drawn back up without the blur
            // shows the picture's own colour.
            val left = frame.getPixel(width / 2 - width / 27, y)
            assertTrue(
                "$what: the fill left of the middle at row $y is ${rgb(left)}, not blurred",
                Color.red(left) in 150..218 && Color.blue(left) in 42..110,
            )
            val right = frame.getPixel(width / 2 + width / 27, y)
            assertTrue(
                "$what: the fill right of the middle at row $y is ${rgb(right)}, not blurred",
                Color.red(right) in 42..120 && Color.blue(right) in 140..208,
            )
        }
    }

    /** The picture drawn as it is, red and blue. */
    private fun checkPicture(what: String, frame: Bitmap, top: Float, bottom: Float) {
        val (red, blue) = pictureColours(frame, top, bottom)
        near("$what: the picture's left", red, RED, 8)
        near("$what: the picture's right", blue, BLUE, 8)
    }

    private fun near(what: String, actual: Int, expected: Int, tolerance: Int) {
        val close = abs(Color.red(actual) - Color.red(expected)) <= tolerance &&
            abs(Color.green(actual) - Color.green(expected)) <= tolerance &&
            abs(Color.blue(actual) - Color.blue(expected)) <= tolerance
        assertTrue("$what: ${rgb(actual)}, not ${rgb(expected)}", close)
    }

    /** [b] over [a] at [share]. */
    private fun mix(a: Int, b: Int, share: Float): Int {
        fun channel(of: (Int) -> Int) = (of(a) * (1 - share) + of(b) * share).toInt()
        return Color.rgb(channel(Color::red), channel(Color::green), channel(Color::blue))
    }

    /** [colour] at [opacity] over black. */
    private fun scaled(colour: Int, opacity: Float): Int = mix(Color.BLACK, colour, opacity)

    private fun rgb(colour: Int) =
        "(${Color.red(colour)}, ${Color.green(colour)}, ${Color.blue(colour)})"

    /** At least [share] of the pixels within [tolerance] on every channel. */
    private fun assertSimilar(
        what: String,
        expected: Bitmap,
        actual: Bitmap,
        tolerance: Int,
        share: Double,
    ) {
        val matched = Offscreen.match(expected, actual, tolerance)
        Log.i(TAG, "$what: ${"%.4f".format(matched)} of pixels match")
        if (matched < share) {
            File(context.cacheDir, "golden-$what-expected.png").outputStream().use {
                expected.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            File(context.cacheDir, "golden-$what-actual.png").outputStream().use {
                actual.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        assertTrue("$what: only ${"%.4f".format(matched)} of pixels match", matched >= share)
    }

    private companion object {
        const val TAG = "BlurBackgroundGolden"
        val RED = Color.rgb(230, 40, 30)
        val GREEN = Color.rgb(40, 200, 60)
        val BLUE = Color.rgb(30, 60, 220)
        val YELLOW = Color.rgb(240, 210, 40)

        /** The picture's band in a 9:16 frame: 16:9 across the full width. */
        const val TOP = 0.5f - (9f / 16) * (9f / 16) / 2
        const val BOTTOM = 1 - TOP
    }
}
