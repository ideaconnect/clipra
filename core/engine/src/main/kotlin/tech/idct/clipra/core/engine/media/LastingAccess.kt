package tech.idct.clipra.core.engine.media

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Lasting read access to a picked or shared item, so a project can still read it once the
 * activity that got it has finished (#226, #338). Not every provider offers it: a share never
 * did on the phones measured.
 */
fun interface LastingAccess {
    /** Takes lasting read access to [uri]; false when its provider offers none. */
    fun take(uri: Uri): Boolean

    companion object {
        /** Asks the provider through the content resolver, as Clipra does on a phone. */
        fun of(context: Context): LastingAccess = LastingAccess { uri ->
            try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
                true
            } catch (_: SecurityException) {
                false
            }
        }
    }
}
