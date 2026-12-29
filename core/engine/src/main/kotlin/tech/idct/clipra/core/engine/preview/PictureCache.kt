package tech.idct.clipra.core.engine.preview

import android.graphics.Bitmap
import android.util.LruCache
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException

/**
 * The pictures the preview has made, up to [maxBytes] of them (#534): the ones used longest ago
 * go first. The compositor asks for them on its GL thread while [background] makes the next ones.
 */
internal class PictureCache(private val background: Executor, maxBytes: Int = MAX_BYTES) {
    /**
     * A picture that is dropped is left to the garbage collector: the GL thread may be uploading
     * it just then, so it must not be recycled here.
     */
    private val pictures = object : LruCache<Any, Bitmap>(maxBytes) {
        override fun sizeOf(key: Any, value: Bitmap): Int = value.allocationByteCount
    }

    /** The pictures being made and those waiting for [background]. */
    private val making = ConcurrentHashMap<Any, FutureTask<Bitmap?>>()

    /** How much memory the pictures kept take. */
    val bytes: Int get() = pictures.size()

    /**
     * The picture of [key], from [make] when it isn't kept: here and now, unless [background] is
     * at it already; then this waits for that. Null when [make] gives none, which isn't kept.
     */
    fun get(key: Any, make: () -> Bitmap?): Bitmap? {
        pictures.get(key)?.let { return it }
        val task = task(key, make)
        // Does nothing once the task has begun elsewhere.
        task.run()
        return task.get()
    }

    /** Has [make] make the picture of [key] in the [background], unless it is there. */
    fun prepare(key: Any, make: () -> Bitmap?) {
        if (pictures.get(key) != null) return
        val task = task(key, make)
        try {
            background.execute(task)
        } catch (_: RejectedExecutionException) {
            // The preview was released meanwhile.
            making.remove(key, task)
        }
    }

    private fun task(key: Any, make: () -> Bitmap?): FutureTask<Bitmap?> =
        making.computeIfAbsent(key) {
            FutureTask {
                try {
                    // Another task may have made it since the asker looked.
                    pictures.get(key) ?: make()?.also { pictures.put(key, it) }
                } finally {
                    making.remove(key)
                }
            }
        }

    companion object {
        /**
         * Eleven photos of 12 megapixels at preview size: the nine of a 3×3 mosaic fit, so an
         * edit doesn't decode them again.
         */
        const val MAX_BYTES = 128 * 1024 * 1024
    }
}
