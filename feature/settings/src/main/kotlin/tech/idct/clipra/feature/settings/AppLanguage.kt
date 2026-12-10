package tech.idct.clipra.feature.settings

import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import javax.inject.Inject

/** Clipra's own language (#337): the phone's, or English or Polish whatever the phone uses. */
enum class AppLanguage(
    /** The language tag Clipra asks for; empty to follow the phone. */
    val tag: String,
) {
    System(""),
    English("en"),
    Polish("pl"),
    ;

    /** The locale list that chooses this language; the empty list follows the phone. */
    fun locales(): LocaleListCompat = if (tag.isEmpty()) {
        LocaleListCompat.getEmptyLocaleList()
    } else {
        LocaleListCompat.forLanguageTags(tag)
    }

    companion object {
        /** The choice [locales] stand for: the phone's language when they name neither. */
        fun of(locales: LocaleListCompat): AppLanguage =
            entries.firstOrNull { it.tag == locales[0]?.language } ?: System
    }
}

/**
 * Where Clipra's language is kept (#337), so Settings' tests can use a fake. The empty list
 * means the phone's language.
 */
interface AppLanguages {
    fun get(): LocaleListCompat

    /** Applies [locales]: the activity is recreated in that language, its view models kept. */
    fun set(locales: LocaleListCompat)
}

/**
 * AppCompat keeps the language. Android 13 and later get it through their LocaleManager, so the
 * system's per-app language page shows the same choice; on Android 10 to 12 AppCompat stores it
 * itself (the manifest's AppLocalesMetadataHolderService) and applies it to the activity.
 */
class AppCompatLanguages @Inject constructor() : AppLanguages {
    override fun get(): LocaleListCompat = AppCompatDelegate.getApplicationLocales()

    override fun set(locales: LocaleListCompat) = AppCompatDelegate.setApplicationLocales(locales)
}
