package tech.idct.clipra.core.engine.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.media.ExifInterface
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Photos that aren't 8-bit sRGB come out of [Thumbnails.decodePhoto] as 8-bit sRGB (#532): the
 * compositor hands a bitmap's numbers to GL as they are. Native graphics decode with the real
 * Skia; without them nothing is decoded. `ThumbnailsTest` has a HEIC on a device, where another
 * decoder reads it.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoColorsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
    private val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)

    @Test
    fun aJpegInAWiderSpaceKeepsItsColours() {
        for (space in listOf(p3, ColorSpace.get(ColorSpace.Named.ADOBE_RGB))) {
            for (colour in listOf(Color.RED, Color.GREEN, ORANGE)) {
                val file = jpeg(space, colour)
                assertNotEquals(srgb, BitmapFactory.decodeFile(file.path).colorSpace)

                assertSrgb(colour, decoded(file))
            }
        }
    }

    /** Turned by its EXIF orientation, a photo goes through a second bitmap. */
    @Test
    fun aTurnedPhotoKeepsItsColour() {
        val file = jpeg(p3, Color.RED)
        ExifInterface(file.path).apply {
            setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_ROTATE_90.toString(),
            )
            saveAttributes()
        }

        val photo = decoded(file)

        assertEquals(HEIGHT to WIDTH, photo.width to photo.height)
        assertSrgb(Color.RED, photo)
    }

    @Test
    fun anSrgbPhotoKeepsItsPixels() {
        val file = jpeg(srgb, ORANGE)

        assertTrue(decoded(file).sameAs(BitmapFactory.decodeFile(file.path)))
    }

    /** Android decodes 16 bits a channel to `RGBA_F16`, which holds colours outside sRGB. */
    @Test
    fun a16BitPhotoIsClippedToSrgb() {
        val p3Red = Color.pack(1f, 0f, 0f, 1f, p3)
        val file = photo(Bitmap.CompressFormat.PNG, p3, p3Red, Bitmap.Config.RGBA_F16)
        assertEquals(Bitmap.Config.RGBA_F16, BitmapFactory.decodeFile(file.path).config)

        assertSrgb(Color.RED, decoded(file))
    }

    @Test
    fun transparencyStaysAsItWas() {
        val halfRed = Color.pack(Color.argb(128, 255, 0, 0))

        val transparent = decoded(photo(Bitmap.CompressFormat.PNG, p3, halfRed))
        val opaque = decoded(jpeg(p3, Color.RED))

        // Stored premultiplied by about half, in 8 bits, its colour comes back a few levels off.
        assertSrgb(Color.RED, transparent, within = 8f)
        assertTrue(transparent.hasAlpha())
        assertEquals(128, Color.alpha(transparent.getPixel(0, 0)))
        assertSrgb(Color.RED, opaque)
        assertFalse(opaque.hasAlpha())
    }

    private fun jpeg(space: ColorSpace, colour: Int): File =
        photo(Bitmap.CompressFormat.JPEG, space, Color.pack(colour))

    /** A file of a picture in [space], all of it [colour], which may be of another space. */
    private fun photo(
        format: Bitmap.CompressFormat,
        space: ColorSpace,
        colour: Long,
        config: Bitmap.Config = Bitmap.Config.ARGB_8888,
    ): File {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, config, true, space)
        bitmap.eraseColor(colour)
        return folder.newFile().apply {
            outputStream().use { bitmap.compress(format, 100, it) }
        }
    }

    private fun decoded(file: File): Bitmap =
        Thumbnails.decodePhoto(context, Uri.fromFile(file), WIDTH)!!

    /** [photo] is 8-bit sRGB, its corners [colour] to [within] that many levels. */
    private fun assertSrgb(colour: Int, photo: Bitmap, within: Float = 2f) {
        assertEquals(srgb, photo.colorSpace)
        assertEquals(Bitmap.Config.ARGB_8888, photo.config)
        for (pixel in listOf(
            photo.getPixel(0, 0),
            photo.getPixel(photo.width - 1, photo.height - 1),
        )) {
            val message = "${Integer.toHexString(pixel)} for ${Integer.toHexString(colour)}"
            assertEquals(message, Color.red(colour).toFloat(), Color.red(pixel).toFloat(), within)
            assertEquals(
                message,
                Color.green(colour).toFloat(),
                Color.green(pixel).toFloat(),
                within,
            )
            assertEquals(message, Color.blue(colour).toFloat(), Color.blue(pixel).toFloat(), within)
        }
    }

    private companion object {
        const val WIDTH = 32
        const val HEIGHT = 16
        const val ORANGE = 0xFFE07020.toInt()
    }
}
