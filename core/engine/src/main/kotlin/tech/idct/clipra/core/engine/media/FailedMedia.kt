package tech.idct.clipra.core.engine.media

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import tech.idct.clipra.core.model.MediaAsset
import java.util.concurrent.ConcurrentHashMap

/**
 * The media a tool that reads them in the background has failed on since the app started, each
 * with the file that was tried (#500). An edit doesn't try such a media again while that is
 * still the file to read; only asking for it does.
 */
internal class FailedMedia(context: Context, cache: MediaCache) {
    private val resolver =
        ProjectMediaResolver(context, cache, forExport = false, maxImageSide = 1)
    private val tried = ConcurrentHashMap<String, String>()
    private val failed = MutableStateFlow<Set<String>>(emptySet())

    /** The ids of the media that failed. */
    val ids: StateFlow<Set<String>> = failed.asStateFlow()

    /** What a tool reads of [asset]: the proxy, the original, or nothing while that is gone. */
    fun file(asset: MediaAsset): String = resolver.source(asset).orEmpty()

    /**
     * Keeps [asset] as failed. [source] is what [file] gave before the attempt read it: a proxy
     * made during the attempt is another file to read.
     */
    fun add(asset: MediaAsset, source: String) {
        tried[asset.id] = source
        failed.update { it + asset.id }
    }

    /** Takes [asset] out, as it is asked for again or has worked; whether it was in. */
    fun forget(asset: MediaAsset): Boolean = asset.id in failed.getAndUpdate { it - asset.id }

    /** Whether [asset] failed and the file to read is still the one that was tried. */
    fun holds(asset: MediaAsset): Boolean =
        asset.id in failed.value && tried[asset.id] == file(asset)
}
