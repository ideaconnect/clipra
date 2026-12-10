package tech.idct.clipra.core.model

import java.io.File

/**
 * The voiceovers recorded in Clipra (#41), in [folder] (`files/recordings`, app storage the
 * cache clearing leaves alone). The recorder writes into this folder and the clean-up of files no
 * project links reads it (#361), so both take the one instance the app provides.
 *
 * A link is a recording only by where it points, as a copy is ([SharedCopies.copyAt]): a `file:`
 * link whose canonical path lies directly inside [folder].
 */
class Recordings(val folder: File) {
    /**
     * The recording [link] points at, or null when it points anywhere else: another scheme, a
     * path outside [folder] or below one of its folders (`..` and links are resolved first), or a
     * link that isn't a URI at all.
     */
    fun recordingAt(link: String): File? = fileDirectlyIn(folder, link)

    companion object {
        /** The folder's name in app storage. */
        const val FOLDER = "recordings"
    }
}
