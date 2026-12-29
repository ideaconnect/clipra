package tech.idct.clipra.core.engine.preview

import android.graphics.Bitmap
import tech.idct.clipra.core.engine.render.MediaResolver
import tech.idct.clipra.core.model.CubeLut
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.TextSpec

/**
 * [inner] for the preview, which builds its timeline again at every edit: photos and still texts
 * come from [pictures] (#534), and what opened or was read once isn't asked for again. Captions
 * and moments of a text animation (#33) are drawn once, when they show.
 *
 * The timeline is built on the main thread; the compositor asks for pictures on its GL thread.
 */
internal class CachingResolver(
    private val inner: MediaResolver,
    private val pictures: PictureCache,
) : MediaResolver by inner {
    /** By address too: a photo that was found again (#213) keeps its id. */
    private data class PhotoKey(val id: String, val uri: String)

    private data class TextKey(val spec: TextSpec, val card: Boolean, val w: Int, val h: Int)

    /** What [inner] said of each photo that opened, by address. */
    private val opened = HashMap<String, String>()
    private val luts = HashMap<String, CubeLut?>()

    override val keepsPictures: Boolean get() = true

    /** Opening a photo costs a few milliseconds, so one that opened isn't tried again. */
    override fun source(asset: MediaAsset): String? {
        if (asset.kind != MediaKind.Photo) return inner.source(asset)
        return opened[asset.uri] ?: inner.source(asset)?.also { opened[asset.uri] = it }
    }

    override fun image(asset: MediaAsset): Bitmap? =
        pictures.get(PhotoKey(asset.id, asset.uri)) { inner.image(asset) }

    override fun prepareImage(asset: MediaAsset) =
        pictures.prepare(PhotoKey(asset.id, asset.uri)) { inner.image(asset) }

    override fun text(spec: TextSpec, card: Boolean, width: Int, height: Int): Bitmap? =
        pictures.get(TextKey(spec, card, width, height)) { inner.text(spec, card, width, height) }

    override fun lut(id: String): CubeLut? = luts.getOrPut(id) { inner.lut(id) }
}
