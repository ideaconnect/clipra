package tech.idct.clipra.core.model

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** A point in frame pixels (x right, y down), or in fractions of a source (u right, v down). */
data class Point(val x: Float, val y: Float)

/**
 * Where a clip's picture lands in the frame (#19). The compositor draws with it and the editor
 * draws the handles with it, so both agree at any size.
 *
 * At scale 1 the source covers the frame ([Fit.Fill]) or shows whole inside it ([Fit.Fit]),
 * centred. [Transform.scale] grows it from its centre, [Transform.x] and [Transform.y] move the
 * centre in fractions of the frame, and [Transform.rotation] turns it clockwise by degrees around
 * its centre. Flips mirror the picture in place. The crop trims the source's edges where it is:
 * the rest of the picture keeps its size and position.
 */
object ClipGeometry {
    /** The source size at scale 1, before [Transform.scale]. */
    fun baseScale(fit: Fit, frame: Size, source: Size): Float {
        if (source.width <= 0 || source.height <= 0) return 1f
        val horizontal = frame.width.toFloat() / source.width
        val vertical = frame.height.toFloat() / source.height
        return if (fit == Fit.Fill) maxOf(horizontal, vertical) else minOf(horizontal, vertical)
    }

    /** The frame point that shows the source point ([u], [v]), in fractions of the source. */
    fun toFrame(transform: Transform, frame: Size, source: Size, u: Float, v: Float): Point {
        val (width, height) = drawnSize(transform, frame, source)
        val flippedU = if (transform.flipHorizontal) 1 - u else u
        val flippedV = if (transform.flipVertical) 1 - v else v
        val offsetX = (flippedU - 0.5f) * width
        val offsetY = (flippedV - 0.5f) * height
        val angle = Math.toRadians(transform.rotation.toDouble())
        val cos = cos(angle).toFloat()
        val sin = sin(angle).toFloat()
        val centre = centre(transform, frame)
        return Point(
            centre.x + offsetX * cos - offsetY * sin,
            centre.y + offsetX * sin + offsetY * cos,
        )
    }

    /** The source point (fractions, possibly outside 0 to 1) under the frame [point]. */
    fun toSource(transform: Transform, frame: Size, source: Size, point: Point): Point {
        val (width, height) = drawnSize(transform, frame, source)
        val centre = centre(transform, frame)
        val dx = point.x - centre.x
        val dy = point.y - centre.y
        val angle = Math.toRadians(transform.rotation.toDouble())
        val cos = cos(angle).toFloat()
        val sin = sin(angle).toFloat()
        val offsetX = dx * cos + dy * sin
        val offsetY = -dx * sin + dy * cos
        val u = if (width == 0f) 0.5f else offsetX / width + 0.5f
        val v = if (height == 0f) 0.5f else offsetY / height + 0.5f
        return Point(
            if (transform.flipHorizontal) 1 - u else u,
            if (transform.flipVertical) 1 - v else v,
        )
    }

    /**
     * The corners of the picture as drawn (after the crop), by source corner: top-left,
     * top-right, bottom-left, bottom-right of the source.
     */
    fun corners(transform: Transform, frame: Size, source: Size): List<Point> {
        val left = transform.cropLeft
        val right = 1 - transform.cropRight
        val top = transform.cropTop
        val bottom = 1 - transform.cropBottom
        return listOf(
            toFrame(transform, frame, source, left, top),
            toFrame(transform, frame, source, right, top),
            toFrame(transform, frame, source, left, bottom),
            toFrame(transform, frame, source, right, bottom),
        )
    }

    /** The corners of the whole source, ignoring the crop, in the order of [corners]. */
    fun uncroppedCorners(transform: Transform, frame: Size, source: Size): List<Point> = corners(
        transform.copy(cropLeft = 0f, cropTop = 0f, cropRight = 0f, cropBottom = 0f),
        frame,
        source,
    )

    /** Where the picture's centre is, in frame pixels. */
    fun centre(transform: Transform, frame: Size): Point =
        Point(frame.width * (0.5f + transform.x), frame.height * (0.5f + transform.y))

    /** Whether the frame [point] is on the drawn (cropped) picture. */
    fun contains(transform: Transform, frame: Size, source: Size, point: Point): Boolean {
        val (u, v) = toSource(transform, frame, source, point)
        return u in transform.cropLeft..(1 - transform.cropRight) &&
            v in transform.cropTop..(1 - transform.cropBottom)
    }

    /**
     * Where the Blur background (#334) draws a clip's picture on a [target]-sized texture: the
     * clip's own [corners] (as [corners] gives them, in frame pixels) moved to the target's middle
     * and scaled about it as little as covers the target, so the fill keeps the clip's turn and
     * flips. The result is in the same order, in the target's pixels (y down). Null when the
     * corners span nothing.
     */
    fun fillCorners(corners: List<Point>, target: Size): List<Point>? {
        val (topLeft, topRight, bottomLeft) = corners
        // The picture's sides: along its top, left to right, and down its left.
        val acrossX = topRight.x - topLeft.x
        val acrossY = topRight.y - topLeft.y
        val downX = bottomLeft.x - topLeft.x
        val downY = bottomLeft.y - topLeft.y
        val det = acrossX * downY - acrossY * downX
        if (abs(det) < FLOAT_EPSILON) return null
        val width = target.width.toFloat()
        val height = target.height.toFloat()
        // Each corner of the target from its middle, in sides of the picture: the farthest sets
        // the scale (the opposite corners reach as far).
        val scale = listOf(-0.5f to -0.5f, 0.5f to -0.5f).maxOf { (cornerX, cornerY) ->
            val x = cornerX * width
            val y = cornerY * height
            val a = (x * downY - y * downX) / det
            val b = (acrossX * y - acrossY * x) / det
            2 * maxOf(abs(a), abs(b))
        }

        fun at(a: Float, b: Float) = Point(
            width / 2 + scale * (a * acrossX + b * downX),
            height / 2 + scale * (a * acrossY + b * downY),
        )
        return listOf(at(-0.5f, -0.5f), at(0.5f, -0.5f), at(-0.5f, 0.5f), at(0.5f, 0.5f))
    }

    /**
     * Whether a picture placed at [corners] (frame pixels, as [corners] gives them) covers its
     * region upright: the [frame], or its mosaic [cell]. Turned by a quarter it may cover it, but
     * counts as not. Half a pixel of slack either way.
     */
    fun covers(corners: List<Point>, cell: CellRect?, frame: Size): Boolean {
        val (topLeft, topRight, bottomLeft, bottomRight) = corners
        val level = abs(topLeft.y - topRight.y) < SLACK && abs(bottomLeft.y - bottomRight.y) < SLACK
        val plumb = abs(topLeft.x - bottomLeft.x) < SLACK && abs(topRight.x - bottomRight.x) < SLACK
        if (!level || !plumb) return false
        val region = cell ?: CellRect(0f, 0f, 1f, 1f)
        val width = frame.width.toFloat()
        val height = frame.height.toFloat()
        return minOf(topLeft.x, topRight.x) <= region.left * width + SLACK &&
            maxOf(topLeft.x, topRight.x) >= (region.left + region.width) * width - SLACK &&
            minOf(topLeft.y, bottomLeft.y) <= region.top * height + SLACK &&
            maxOf(topLeft.y, bottomLeft.y) >= (region.top + region.height) * height - SLACK
    }

    /** The angle of [point] around [centre], in degrees clockwise from the x axis. */
    fun angle(centre: Point, point: Point): Float =
        Math.toDegrees(atan2(point.y - centre.y, point.x - centre.x).toDouble()).toFloat()

    fun distance(a: Point, b: Point): Float = hypot(a.x - b.x, a.y - b.y)

    private fun drawnSize(transform: Transform, frame: Size, source: Size): Pair<Float, Float> {
        val known = source.width > 0 && source.height > 0
        val sourceWidth = if (known) source.width else frame.width
        val sourceHeight = if (known) source.height else frame.height
        val scale = baseScale(transform.fit, frame, Size(sourceWidth, sourceHeight)) *
            transform.scale
        return sourceWidth * scale to sourceHeight * scale
    }

    /** How far off a picture's edge may be and still cover its region, in pixels. */
    private const val SLACK = 0.5f

    /** The smallest area [fillCorners] takes for a picture (Rust's `f32::EPSILON`). */
    private const val FLOAT_EPSILON = 1.1920929e-7f
}
