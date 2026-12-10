package tech.idct.clipra.feature.settings

import android.os.Bundle
import android.os.Looper
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tech.idct.clipra.core.designsystem.ClipraTheme

/**
 * Clipra's language applies at once (#337), through the app's [AppCompatLanguages]. At Android
 * 10 AppCompat applies it itself: it recreates the activity, which shows Settings in the chosen
 * language, and in the phone's language again after System.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [29], qualifiers = "w390dp-h844dp-xhdpi")
class SettingsLanguageTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val languages = AppCompatLanguages()

    /** An AppCompatActivity with an AppCompat theme, as the app's MainActivity is. */
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(androidx.appcompat.R.style.Theme_AppCompat_NoActionBar)
            super.onCreate(savedInstanceState)
            val language = AppLanguage.of(AppCompatLanguages().get())
            setContent {
                ClipraTheme {
                    SettingsScreen(
                        state = SettingsUiState(language = language),
                        actions = SettingsActions(
                            onBack = {},
                            onPro = {},
                            onRestore = {},
                            onExportDefaults = {},
                            onClearCache = {},
                            onModels = {},
                            onAdPrivacy = {},
                            onLicenses = {},
                        ),
                    )
                }
            }
        }
    }

    /** AppCompat keeps the choice in a static field, which outlives a test. */
    @After
    fun tearDown() {
        languages.set(AppLanguage.System.locales())
    }

    @Test
    fun settingsSwitchesToPolishAndBackToThePhonesLanguage() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val english = controller.get()
        compose.onNodeWithText("Settings").assertExists()
        compose.onNodeWithText("System").assertIsSelected()

        languages.set(AppLanguage.Polish.locales())
        shadowOf(Looper.getMainLooper()).idle()
        val polish = controller.get()
        assertNotSame(english, polish)
        compose.onNodeWithText("Ustawienia").assertExists()
        compose.onNodeWithText("Polski").assertIsSelected()
        compose.onNodeWithText("Settings").assertDoesNotExist()

        // Robolectric gives an activity the application's own context, so AppCompat's Polish
        // reaches the application's configuration too. On a phone that one keeps the system's
        // language, and System goes back to it: put the qualifiers' English back first.
        assertEquals("pl", polish.applicationContext.resources.configuration.locales[0].language)
        RuntimeEnvironment.setQualifiers("en-rUS-w390dp-h844dp-xhdpi")

        languages.set(AppLanguage.System.locales())
        shadowOf(Looper.getMainLooper()).idle()
        assertNotSame(polish, controller.get())
        compose.onNodeWithText("Settings").assertExists()
        compose.onNodeWithText("System").assertIsSelected()
        compose.onNodeWithText("Ustawienia").assertDoesNotExist()
    }
}
