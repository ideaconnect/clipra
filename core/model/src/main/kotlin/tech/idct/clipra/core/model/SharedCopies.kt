package tech.idct.clipra.core.model

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/**
 * Clipra's own copies of media shared by other apps (#338), in [folder] (`files/shared`, app
 * storage the cache clearing leaves alone). A share grants read access only while the activity
 * that received it is open, so an item Clipra can't keep access to is copied here at import, and
 * the project links the copy.
 *
 * A copy is named by its content's fingerprint (the media id), so the same content shared twice
 * is kept once. A link is a copy only by where it points: a `file:` link whose canonical path lies
 * directly inside [folder]. Projects need no field for it, and a project file from elsewhere can
 * never make Clipra take anything outside the folder for a copy.
 */
class SharedCopies(val folder: File) {
    /**
     * The file that holds the content with [fingerprint]: `<fingerprint>.<extension>`, the
     * extension only when it is a plain one (letters and digits, at most 8), else none.
     */
    fun file(fingerprint: String, extension: String?): File {
        require(PLAIN_NAME.matches(fingerprint)) { "A fingerprint is a plain file name" }
        val suffix = extension?.lowercase()?.takeIf { PLAIN_EXTENSION.matches(it) }
        return File(folder, if (suffix == null) fingerprint else "$fingerprint.$suffix")
    }

    /**
     * The copy [link] points at, or null when it points anywhere else: another scheme, a path
     * outside [folder] or below one of its folders (`..` and links are resolved first), or a
     * link that isn't a URI at all.
     */
    fun copyAt(link: String): File? = fileDirectlyIn(folder, link)

    companion object {
        /** The folder's name in app storage. */
        const val FOLDER = "shared"

        /**
         * The ending of a copy still being written, beside where it goes. The importer removes
         * one a killed app left once it is a day old; nothing else touches it.
         */
        const val PARTIAL = ".part"

        private val PLAIN_NAME = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,199}")
        private val PLAIN_EXTENSION = Regex("[a-z0-9]{1,8}")
    }
}

/**
 * The file [link] points at when it lies directly inside [folder], after resolving `..` and
 * symbolic links; null for another scheme, a path anywhere else, or a link that isn't a URI.
 */
internal fun fileDirectlyIn(folder: File, link: String): File? {
    val file = try {
        File(URI(link)).canonicalFile
    } catch (_: IllegalArgumentException) {
        return null
    } catch (_: URISyntaxException) {
        return null
    } catch (_: IOException) {
        return null
    }
    val inside = try {
        folder.canonicalFile
    } catch (_: IOException) {
        return null
    }
    return file.takeIf { it.parentFile == inside }
}
