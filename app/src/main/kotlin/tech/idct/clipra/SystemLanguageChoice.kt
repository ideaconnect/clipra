package tech.idct.clipra

import android.app.LocaleManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.appcompat.app.AppLocalesMetadataHolderService

/**
 * Keeps a language chosen on Android's per-app page before Clipra's first start (#367).
 *
 * With `autoStoreLocales` (the manifest's AppLocalesMetadataHolderService), AppCompat 1.8's first
 * `attachBaseContext` on Android 13 and later queues a one-time sync that hands the language it
 * stored on Android 12 or earlier to the system. That sync reads the current choice only through
 * a registered activity, which does not exist yet, so it finds none and writes AppCompat's own
 * stored list (empty on a fresh install) over the system's choice. That resets a choice made on
 * the system page before the first start, or restored onto a new phone.
 *
 * AppCompat marks the sync as done by enabling the holder service, and skips it once that mark
 * is set. So when the system already holds a choice and the mark is not set yet, this sets it
 * first. With no system choice the sync is left to AppCompat, which still hands over a language
 * stored before an update to Android 13. Below 13 the mark stays off for that same hand-over.
 *
 * This leans on how AppCompat marks its sync. `SystemLanguageChoiceTest` runs AppCompat's real
 * sync, so an AppCompat update that changes the mark turns it red. Call it from
 * [ClipraApplication.onCreate], which runs before the first activity queues the sync.
 */
internal fun keepTheSystemsLanguageChoice(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val holder = ComponentName(context, AppLocalesMetadataHolderService::class.java)
    val packages = context.packageManager
    if (packages.getComponentEnabledSetting(holder) ==
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    ) {
        return
    }
    if (context.getSystemService(LocaleManager::class.java).applicationLocales.isEmpty) return
    packages.setComponentEnabledSetting(
        holder,
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
        PackageManager.DONT_KILL_APP,
    )
}
