package tech.idct.clipra.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Where the Blur background (#334) draws its picture ([ClipGeometry.fillCorners]) and when a clip
 * hides it ([ClipGeometry.covers]), ported from clipra-desktop's `fill_corners` and `covers`
 * tests with their numbers.
 */
class ClipGeometryFillTest {
    /** The upright corners of a [width] × [height] picture cropped as given, at scale 1. */
    private fun upright(
        width: Float,
        height: Float,
        cropLeft: Float = 0f,
        cropTop: Float = 0f,
        cropRight: Float = 0f,
        cropBottom: Float = 0f,
    ): List<Point> {
        val x0 = cropLeft * width
        val x1 = (1 - cropRight) * width
        val y0 = cropTop * height
        val y1 = (1 - cropBottom) * height
        return listOf(Point(x0, y0), Point(x1, y0), Point(x0, y1), Point(x1, y1))
    }

    /**
     * Where [point] lands in [corners]' own sides: 0 at `corners[0]` and `corners[2]`, 1 at
     * `corners[1]` and `corners[3]` across; 0 to 1 down. The inverse of the placement
     * [ClipGeometry.fillCorners] computes.
     */
    private fun window(corners: List<Point>, point: Point): Point {
        val (topLeft, topRight, bottomLeft) = corners
        val acrossX = topRight.x - topLeft.x
        val acrossY = topRight.y - topLeft.y
        val downX = bottomLeft.x - topLeft.x
        val downY = bottomLeft.y - topLeft.y
        val det = acrossX * downY - acrossY * downX
        val x = point.x - topLeft.x
        val y = point.y - topLeft.y
        return Point((x * downY - y * downX) / det, (acrossX * y - acrossY * x) / det)
    }

    private fun fill(corners: List<Point>, width: Int, height: Int): List<Point> {
        val out = ClipGeometry.fillCorners(corners, Size(width, height))
        assertNotNull("no fill", out)
        return out!!
    }

    /**
     * Asserts which part of the picture placed by [corners] a [width] × [height] target shows:
     * [left] to [right] across it and [top] to [bottom] down, in fractions of the picture.
     */
    private fun assertShows(
        what: String,
        corners: List<Point>,
        width: Int,
        height: Int,
        left: Float,
        right: Float,
        top: Float,
        bottom: Float,
    ) {
        val out = fill(corners, width, height)
        val from = window(out, Point(0f, 0f))
        val to = window(out, Point(width.toFloat(), height.toFloat()))
        assertEquals("$what: left", left, from.x, 1e-4f)
        assertEquals("$what: right", right, to.x, 1e-4f)
        assertEquals("$what: top", top, from.y, 1e-4f)
        assertEquals("$what: bottom", bottom, to.y, 1e-4f)
    }

    @Test
    fun anUprightFillCoversItsRegionWithThePicturesMiddle() {
        // The share of a 16:9 picture's width a 9:16 target shows.
        val half = (9f / 16) / (16f / 9) / 2
        // A 16:9 picture filling a 9:16 target: its middle columns, the whole height.
        val wide = upright(1920f, 1080f)
        assertShows("16:9 in 9:16", wide, 1080, 1920, 0.5f - half, 0.5f + half, 0f, 1f)
        // A 9:16 picture filling a 16:9 target: its middle rows, the whole width.
        val tall = upright(1080f, 1920f)
        assertShows("9:16 in 16:9", tall, 1920, 1080, 0f, 1f, 0.5f - half, 0.5f + half)
        // Cropped (a quarter off the left): 1600 × 1200 becomes 1200 × 1200, which fits a square
        // target exactly, so nothing more is cropped.
        val cropped = upright(1600f, 1200f, cropLeft = 0.25f)
        assertShows("cropped", cropped, 500, 500, 0f, 1f, 0f, 1f)
        // A 2:1 picture filling a square target: its middle half, the whole height.
        assertShows("2:1 in 1:1", upright(2000f, 1000f), 1000, 1000, 0.25f, 0.75f, 0f, 1f)
    }

    /** The clip's corners turned and flipped: 320 × 180, Fit, in a 720 × 1280 frame. */
    private val turnedCases = listOf(
        Triple(0f, false, false),
        Triple(30f, false, false),
        Triple(45f, false, false),
        Triple(90f, false, false),
        Triple(-90f, false, false),
        Triple(180f, false, false),
        Triple(0f, true, false),
        Triple(0f, false, true),
        Triple(90f, true, false),
        Triple(135f, true, false),
        Triple(10f, false, true),
    )

    private fun turnedCorners(rotation: Float, flipHorizontal: Boolean, flipVertical: Boolean) =
        ClipGeometry.corners(
            Transform(
                rotation = rotation,
                flipHorizontal = flipHorizontal,
                flipVertical = flipVertical,
                fit = Fit.Fit,
            ),
            Size(720, 1280),
            Size(320, 180),
        )

    /**
     * clipra-desktop#168: at any turn and flip, the fill's own sides point the same way as the
     * clip's (so it is turned and mirrored the same way), and it just covers the target: every
     * corner of the target inside it, the farthest on its edge.
     */
    @Test
    fun aTurnedOrFlippedFillKeepsTheClipsSenseAndCoversItsRegion() {
        val width = 180f
        val height = 320f
        for ((rotation, flipHorizontal, flipVertical) in turnedCases) {
            val what = "rotation $rotation, flipped $flipHorizontal $flipVertical"
            val corners = turnedCorners(rotation, flipHorizontal, flipVertical)
            val out = fill(corners, 180, 320)
            // The top side and the left side: parallel to the clip's, with the same sense.
            for ((from, to) in listOf(0 to 1, 0 to 2)) {
                val clipX = corners[to].x - corners[from].x
                val clipY = corners[to].y - corners[from].y
                val fillX = out[to].x - out[from].x
                val fillY = out[to].y - out[from].y
                val cross = clipX * fillY - clipY * fillX
                val length = sqrt(clipX * clipX + clipY * clipY)
                assertTrue("$what: not parallel ($cross)", abs(cross) < 1e-2f * length)
                assertTrue("$what: sense flipped", clipX * fillX + clipY * fillY > 0)
            }
            var farthest = 0f
            val targetCorners =
                listOf(Point(0f, 0f), Point(width, 0f), Point(0f, height), Point(width, height))
            for (point in targetCorners) {
                val (u, v) = window(out, point)
                val reach = maxOf(abs(u - 0.5f), abs(v - 0.5f))
                assertTrue("$what: outside at $point ($reach)", reach < 0.5f + 1e-4f)
                farthest = maxOf(farthest, reach)
            }
            assertEquals("$what: nothing touches the edge", 0.5f, farthest, 1e-4f)
        }
    }

    /**
     * The fill's middle is the target's middle, on its own: "inside, one corner on the edge" also
     * holds for a larger fill moved off centre.
     */
    @Test
    fun theFillIsCentredOnItsTarget() {
        for ((rotation, flipHorizontal, flipVertical) in turnedCases) {
            val out = fill(turnedCorners(rotation, flipHorizontal, flipVertical), 180, 320)
            val what = "rotation $rotation, flipped $flipHorizontal $flipVertical"
            // The diagonals meet in the middle of the fill.
            assertEquals("$what: x", 90f, (out[0].x + out[3].x) / 2, 1e-3f)
            assertEquals("$what: y", 160f, (out[0].y + out[3].y) / 2, 1e-3f)
            assertEquals("$what: x", 90f, (out[1].x + out[2].x) / 2, 1e-3f)
            assertEquals("$what: y", 160f, (out[1].y + out[2].y) / 2, 1e-3f)
        }
    }

    @Test
    fun fourEqualCornersGiveNoFill() {
        assertNull(ClipGeometry.fillCorners(List(4) { Point(12f, 34f) }, Size(100, 200)))
    }

    private val frame = Size(1080, 1920)
    private val landscape = Size(1920, 1080)

    private fun covers(transform: Transform, cell: CellRect? = null, against: CellRect? = cell) =
        ClipGeometry.covers(placed(transform, frame, cell), against, frame)

    /** Where the compositor places a [source] picture: in [cell]'s frame, at its origin. */
    private fun placed(
        transform: Transform,
        frame: Size,
        cell: CellRect?,
        source: Size = landscape,
    ): List<Point> {
        val origin = Cells.origin(frame, cell)
        return ClipGeometry.corners(transform, Cells.size(frame, cell), source)
            .map { Point(it.x + origin.x, it.y + origin.y) }
    }

    @Test
    fun aPictureCoversItsRegionOnlyUpright() {
        assertTrue("Fill", covers(Transform()))
        assertFalse("Fit", covers(Transform(fit = Fit.Fit)))
        assertTrue("flipped across", covers(Transform(flipHorizontal = true)))
        assertTrue("flipped down", covers(Transform(flipVertical = true)))
        assertTrue("flipped both", covers(Transform(flipHorizontal = true, flipVertical = true)))
        assertFalse("turned 1", covers(Transform(rotation = 1f)))
        assertFalse("turned 30", covers(Transform(rotation = 30f)))
        assertFalse("turned 90", covers(Transform(rotation = 90f)))
        // Its bounding corners reach every edge, yet the frame's top right corner shows.
        assertFalse(
            "turned half a degree",
            covers(Transform(scale = 1.1f, y = 0.05f, rotation = 0.5f)),
        )
        assertTrue("turned 180", covers(Transform(rotation = 180f)))
        assertFalse("scale 0.9", covers(Transform(scale = 0.9f)))
        assertTrue("scale 1.2, moved", covers(Transform(scale = 1.2f, x = 0.1f, y = 0.1f)))
        assertTrue("moved 0.4", covers(Transform(x = 0.4f)))
        // The picture still reaches past the frame on the left.
        assertTrue("cropped left", covers(Transform(cropLeft = 0.1f)))
        assertFalse("cropped top", covers(Transform(cropTop = 0.1f)))
        val cell = Cells.rect(Format(layout = Layout.Split2), 0)
        assertTrue("its cell", covers(Transform(), cell))
        assertFalse("the frame from a cell", covers(Transform(), cell, against = null))
        assertFalse("Fit in a cell", covers(Transform(fit = Fit.Fit), cell))
    }

    /** clipra-desktop's own boxes, in a 540 × 960 frame. */
    @Test
    fun boxesCoverAsOnTheDesktop() {
        val frame = Size(540, 960)
        fun box(l: Float, t: Float, r: Float, b: Float) =
            listOf(Point(l, t), Point(r, t), Point(l, b), Point(r, b))
        assertTrue(ClipGeometry.covers(box(0f, 0f, 540f, 960f), null, frame))
        // Larger than the frame, or mirrored: still covered.
        assertTrue(ClipGeometry.covers(box(-100f, -10f, 700f, 1000f), null, frame))
        assertTrue(ClipGeometry.covers(box(540f, 0f, 0f, 960f), null, frame))
        // Letterboxed: the fill shows above and below.
        assertFalse(ClipGeometry.covers(box(0f, 328f, 540f, 632f), null, frame))
        val turned = listOf(Point(10f, 0f), Point(540f, 20f), Point(0f, 960f), Point(530f, 980f))
        assertFalse(ClipGeometry.covers(turned, null, frame))
        // In a cell, the cell is what it covers.
        val cell = CellRect(0.5f, 0f, 0.5f, 1f)
        assertTrue(ClipGeometry.covers(box(270f, 0f, 540f, 960f), cell, frame))
        assertFalse(ClipGeometry.covers(box(270f, 100f, 540f, 860f), cell, frame))
    }

    /**
     * Half a pixel of slack is enough for the rounding of [Cells]: Fill covers its region at
     * every ratio, resolution, layout and cell, at the output size and at two odd preview sizes,
     * for pictures of four shapes.
     */
    @Test
    fun fillCoversEveryCellAtEverySize() {
        val shapes = listOf(Size(1920, 1080), Size(1080, 1920), Size(1000, 1000), Size(4000, 3000))
        var placements = 0
        for (ratio in AspectRatio.entries) {
            for (resolution in Resolution.entries) {
                for (layout in Layout.entries) {
                    val format = Format(ratio = ratio, layout = layout, resolution = resolution)
                    val output = format.outputSize
                    val sizes = listOf(1f, 0.4321f, 0.2777f).map { share ->
                        Size(
                            (output.width * share).roundToInt(),
                            (output.height * share).roundToInt(),
                        )
                    }
                    val cells = if (layout ==
                        Layout.Single
                    ) {
                        listOf(null)
                    } else {
                        (0 until layout.cells)
                    }
                    for (size in sizes) {
                        for (index in cells) {
                            val cell = Cells.rect(format, index)
                            for (shape in shapes) {
                                val corners = placed(Transform(), size, cell, shape)
                                assertTrue(
                                    "$ratio $resolution $layout cell $index at $size, $shape",
                                    ClipGeometry.covers(corners, cell, size),
                                )
                                placements++
                            }
                        }
                    }
                }
            }
        }
        assertEquals(5472, placements)
    }
}
