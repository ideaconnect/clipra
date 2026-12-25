package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Turns what was drawn into framebuffers of [width] × [height] into bitmaps, on the GL thread. */
@OptIn(UnstableApi::class)
internal class ReadBack(private val width: Int, private val height: Int) {
    private val pixels =
        ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())

    /** The picture in the focused framebuffer. */
    fun bitmap(): Bitmap {
        pixels.rewind()
        val format = GLES20.GL_RGBA
        GLES20.glReadPixels(0, 0, width, height, format, GLES20.GL_UNSIGNED_BYTE, pixels)
        GlUtil.checkGlError()
        pixels.rewind()
        val read = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        read.copyPixelsFromBuffer(pixels)
        // GL rows run bottom to top.
        val upright = Matrix().apply { postScale(1f, -1f) }
        return Bitmap.createBitmap(read, 0, 0, width, height, upright, false)
            .also { read.recycle() }
    }
}
