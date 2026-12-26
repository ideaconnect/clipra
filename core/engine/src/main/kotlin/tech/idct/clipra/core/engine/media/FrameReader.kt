package tech.idct.clipra.core.engine.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import tech.idct.clipra.core.engine.render.MediaSources
import tech.idct.clipra.core.engine.render.ReadBack
import tech.idct.clipra.core.engine.render.VideoFrameDrawer
import tech.idct.clipra.core.engine.render.VideoFrameSource
import tech.idct.clipra.core.engine.render.retrieverReads
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.Size

/**
 * The pictures of a video, one after another, for what looks for something in them: person masks
 * (#50), faces (#52) and camera motion (#54). They come from the media's proxy when there is one.
 *
 * The system's retriever gives them where it reads the file as Clipra does ([retrieverReads]):
 * every proxy, and every SDR video except one that lists a Dolby Vision track ahead of its base
 * layer. Of an HDR video it stopped after 12 to 16 frames on Android 17 (#495). Every other file
 * is decoded and drawn as the compositor draws it (ADR 0010).
 *
 * A reader belongs to the thread that opened it, and blocks it.
 */
internal interface FrameReader : AutoCloseable {
    /** Frame [index] of the file, at [timeUs] of it, upright. Whoever reads it recycles it. */
    class Frame(val index: Int, val timeUs: Long, val picture: Bitmap)

    /** How many frames the file lists. */
    val count: Int

    /** The frame nearest [timeUs]; not for a file without any. */
    fun nearest(timeUs: Long): Int

    /**
     * The [size] frames from [from] on, in order: fewer at the end of the file, and without those
     * that can't be decoded. The first read may start anywhere, and each one after it where the
     * last one ended or later.
     */
    fun read(from: Int, size: Int): List<Frame>

    companion object {
        /**
         * Reads the pictures of [asset], a video. Throws when it can't be opened: read as if it
         * were SDR, an HDR video would fail or give other pictures.
         */
        fun open(context: Context, cache: MediaCache, asset: MediaAsset): FrameReader {
            val proxy = cache.proxy(asset.id).takeIf { it.exists() }
            val source = proxy?.path ?: asset.uri
            val retrieved = MediaSources.read(context, source) { retrieverReads() }
            val times = FrameTimes.of(context, source)
            if (!retrieved) return DrawnFrames(context, source, times)
            val retriever = MediaMetadataRetriever()
            return try {
                if (proxy != null) {
                    retriever.setDataSource(proxy.path)
                } else {
                    retriever.setDataSource(context, Uri.parse(asset.uri))
                }
                RetrievedFrames(retriever, times, asset)
            } catch (e: Exception) {
                retriever.release()
                throw e
            }
        }
    }
}

/** The frames `MediaMetadataRetriever` gives by their index. */
private class RetrievedFrames(
    private val retriever: MediaMetadataRetriever,
    private val times: FrameTimes,
    private val asset: MediaAsset,
) : FrameReader {
    override val count =
        number(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toInt() ?: 0

    private val durationUs = number(MediaMetadataRetriever.METADATA_KEY_DURATION)
        ?.times(1_000) ?: maxOf(1, asset.durationUs)
    private val params = MediaMetadataRetriever.BitmapParams().apply {
        preferredConfig = Bitmap.Config.ARGB_8888
    }

    private fun number(key: Int): Long? =
        retriever.extractMetadata(key)?.toLongOrNull()?.takeIf { it > 0 }

    override fun nearest(timeUs: Long): Int {
        val even = (timeUs * count / durationUs).toInt()
        return times.nearest(timeUs, even).coerceIn(0, count - 1)
    }

    override fun read(from: Int, size: Int): List<FrameReader.Frame> {
        val some = minOf(size, count - from)
        if (some <= 0) return emptyList()
        return retriever.getFramesAtIndex(from, some, params).mapIndexed { i, frame ->
            val index = from + i
            val timeUs = times.at(index, index.toLong() * durationUs / count)
            val picture = upright(frame)
            if (picture !== frame) frame.recycle()
            FrameReader.Frame(index, timeUs, picture)
        }
    }

    /** [frame] turned upright when the decoder left the video's rotation to the player. */
    private fun upright(frame: Bitmap): Bitmap {
        val shown = asset.displaySize
        val turned = asset.rotation % 180 != 0 && shown.width > 0 &&
            (frame.width > frame.height) != (shown.width > shown.height)
        if (!turned) return frame
        val matrix = Matrix().apply { postRotate(asset.rotation.toFloat()) }
        return Bitmap.createBitmap(frame, 0, 0, frame.width, frame.height, matrix, true)
    }

    override fun close() = retriever.release()
}

/**
 * The frames of [source] as the compositor's decoder and shaders give them: SDR, upright, and at
 * the size a proxy has, so that a tool sees the same before and after the proxy is made. One
 * decoder reads the whole file, in a GL context of the reader's own.
 */
@OptIn(UnstableApi::class)
private class DrawnFrames(context: Context, source: String, private val times: FrameTimes) :
    FrameReader {
    override val count = times.size

    /** What is open, the last first. */
    private val opened = ArrayDeque<() -> Unit>()
    private val video: VideoFrameSource
    private val drawer = VideoFrameDrawer()
    private val size: Size
    private val readBack: ReadBack
    private val framebuffer: Int
    private var seeked = false

    init {
        try {
            val callbacks = HandlerThread("clipra-frame-reader").apply { start() }
            opened.addFirst { callbacks.quitSafely() }
            val display = GlUtil.getDefaultEglDisplay()
            val gl = GlUtil.createEglContext(display)
            // The programs, the texture and the framebuffer go with it.
            opened.addFirst { GlUtil.destroyEglContext(display, gl) }
            GlUtil.createFocusedPlaceholderEglSurface(gl, display)
            video = VideoFrameSource(context, source, Handler(callbacks.looper))
            opened.addFirst(video::release)
            size = ProxyGenerator.size(Size(video.width, video.height))
            readBack = ReadBack(size.width, size.height)
            framebuffer =
                GlUtil.createFboForTexture(GlUtil.createTexture(size.width, size.height, false))
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    override fun nearest(timeUs: Long): Int = times.nearest(timeUs, 0)

    override fun read(from: Int, size: Int): List<FrameReader.Frame> {
        if (!seeked) {
            // Pictures that lead a key frame in an open group of pictures come after it in the
            // file and show ahead of it, but only the group before holds what they refer to. So
            // the seek is for a frame before any that could lead the same key frame. Frames that
            // were cut off have times below 0, to which the extractor doesn't move: it stays at
            // the start of the file, where it is as long as nothing was read.
            video.seekToKeyFrame(times.at(maxOf(0, from - MOST_LEADING), 0))
            seeked = true
        }
        val frames = ArrayList<FrameReader.Frame>(size)
        while (true) {
            val timeUs = video.nextFrameUs() ?: break
            // By its time: the decoder starts at a key frame, and can leave frames out.
            val index = times.nearest(timeUs, 0)
            if (index >= from + size) break
            if (index < from) {
                video.skipNext()
                continue
            }
            video.showNext()
            frames += FrameReader.Frame(index, timeUs, draw())
        }
        return frames
    }

    private fun draw(): Bitmap {
        GlUtil.focusFramebufferUsingCurrentContext(framebuffer, size.width, size.height)
        drawer.draw(video)
        return readBack.bitmap()
    }

    override fun close() {
        while (opened.isNotEmpty()) {
            try {
                opened.removeFirst()()
            } catch (e: Exception) {
                // What was read is good, and the rest is still to be closed.
                Log.w("FrameReader", "A reader didn't close whole", e)
            }
        }
    }

    private companion object {
        /** The most pictures x264 and x265 put between two that others refer to. */
        const val MOST_LEADING = 16
    }
}
