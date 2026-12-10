package tech.idct.clipra

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/**
 * The items of a share from another app (#338): `ACTION_SEND`'s one stream, or
 * `ACTION_SEND_MULTIPLE`'s list in the order the app put them, without empty entries; none for
 * any other intent, or for extras that aren't links. Which of them Clipra reads is the
 * importer's to decide (`MediaImporter.importShared`), so each goes on as it came.
 */
internal object SharedItems {
    fun links(intent: Intent): List<String> = try {
        when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java),
            )

            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(
                intent,
                Intent.EXTRA_STREAM,
                Uri::class.java,
            ).orEmpty().filterNotNull()

            else -> emptyList()
        }.map(Uri::toString)
    } catch (_: RuntimeException) {
        // Another app's extras: a list of something else, or one that can't be unparcelled.
        emptyList()
    }
}
