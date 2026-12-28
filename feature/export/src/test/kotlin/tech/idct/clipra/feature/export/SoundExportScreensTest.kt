package tech.idct.clipra.feature.export

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tech.idct.clipra.core.designsystem.ClipraTheme
import tech.idct.clipra.core.designsystem.adaptive.LocalWindowLayout
import tech.idct.clipra.core.designsystem.adaptive.WindowLayout
import tech.idct.clipra.core.engine.export.ExportFailure
import tech.idct.clipra.core.engine.export.ExportState
import tech.idct.clipra.core.engine.export.SavedExtra
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.export.ExportExtra
import tech.idct.clipra.core.model.export.ExportSettings
import tech.idct.clipra.core.model.export.LeftOutClip
import java.util.Locale

/**
 * The export screens for a project that is only sound (#523): a sound file's options in place of
 * a video's, and no sentence about videos, frames or the Gallery. There is no design board for
 * them; they reuse the Export boards' parts.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi")
class SoundExportScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private val options = RoborazziOptions(
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
    )

    /** 42 s of a detached sound; the video it came from is gone, its layer is left. */
    private val project = Project(
        id = "lisbon",
        name = "Lisbon weekend",
        media = listOf(MediaAsset("tram", "content://1", MediaKind.Video, hasAudio = true)),
        layers = listOf(
            Layer("L1"),
            Layer(
                "L2",
                clips = listOf(
                    Clip("a", ClipType.Audio, 0, 42_000_000, MediaRef("tram", 0, 42_000_000)),
                ),
            ),
        ),
    )

    /** Every extra a video export of the project had chosen; only the project is offered. */
    private val settings = ExportSettings(extras = ExportExtra.entries.toSet())

    private val running = ExportState.Running(
        projectId = "lisbon",
        projectName = "Lisbon weekend",
        fileName = "lisbon-weekend.wav",
        settings = ExportSettings(),
        width = 0,
        height = 0,
        progress = 0.3f,
        framesTotal = 0,
        paused = false,
        secondsLeft = 3,
        soundOnly = true,
        durationUs = 42_000_000,
    )

    private val done = ExportState.Done(
        projectId = "lisbon",
        uri = "content://media/external/audio/media/42",
        fileName = "lisbon-weekend.wav",
        sizeBytes = 8_064_044,
        durationUs = 42_000_000,
        settings = ExportSettings(soundRate = 44_100),
        width = 0,
        height = 0,
        extras = listOf(
            SavedExtra(
                ExportExtra.Project,
                "lisbon-weekend.otio",
                "content://media/external/file/2",
            ),
        ),
        soundOnly = true,
    )

    private fun english() = Locale.setDefault(Locale.US)

    private fun polish() = Locale.setDefault(Locale.forLanguageTag("pl-PL"))

    @Composable
    private fun Export(
        settings: ExportSettings = this.settings,
        onChange: (ExportSettings) -> Unit = {},
    ) = ExportScreen(
        project = project,
        settings = settings,
        support = EncoderSupport(),
        onChange = onChange,
        onExport = {},
        onBack = {},
        ads = ExportAdsLine(proPrice = "10,00 zł", onPro = {}),
        // Frames that must not show, should any be there.
        preview = ExportPreview(
            cover = Bitmap.createBitmap(36, 64, Bitmap.Config.ARGB_8888),
            strip = List(12) { Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888) },
        ),
    )

    private fun showExport(tablet: Boolean = false) {
        val layout = if (tablet) WindowLayout.Tablet else WindowLayout.Phone
        compose.setContent {
            CompositionLocalProvider(LocalWindowLayout provides layout) {
                ClipraTheme { Export() }
            }
        }
    }

    private fun showProgress(state: ExportState, finished: Boolean = false) {
        compose.setContent {
            ClipraTheme {
                ExportProgressScreen(
                    state = state,
                    onKeepEditing = {},
                    onPause = {},
                    onResume = {},
                    onCancel = {},
                    finished = finished,
                )
            }
        }
    }

    private fun showSaved(onShare: () -> Unit = {}, onOpen: () -> Unit = {}) {
        compose.setContent {
            ClipraTheme {
                SavedScreen(
                    done,
                    showPro = true,
                    proPrice = "10,00 zł",
                    onShare = onShare,
                    onOpenGallery = onOpen,
                    onPro = {},
                    onBackToEditing = {},
                    preview = { SoundPlayer(playing = false, onToggle = {}) },
                )
            }
        }
    }

    /** Nothing of a video's is left on the screen, and every text fits. */
    private fun capture(vararg videoWords: String) {
        for (word in videoWords) {
            compose.onNodeWithText(word, substring = true, ignoreCase = true).assertDoesNotExist()
        }
        compose.assertNoTextCut(done.fileName)
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    private fun assertOnlyASoundsOptions() {
        for (tag in listOf("resolution", "codec:H264", "custom-bitrate", "export-cover")) {
            compose.onNodeWithTag(tag).assertDoesNotExist()
        }
        compose.onNodeWithTag("export-strip").assertDoesNotExist()
        for (extra in ExportExtra.entries - ExportExtra.Project) {
            compose.onNodeWithTag("extra:${extra.name}").assertDoesNotExist()
        }
        compose.onNodeWithTag("extra:Project").assertIsSelected()
        compose.onNodeWithTag("format:Wav").assertIsSelected()
        compose.onNodeWithTag("sample-rate").assertExists()
        compose.onNodeWithTag("sound-picture").assertExists()
    }

    @Test
    fun export() {
        english()
        showExport()
        assertOnlyASoundsOptions()
        compose.onNodeWithTag("estimate").assertTextEquals("~8.1 MB")
        compose.onNodeWithText("1.5 Mbps · WAV").assertIsDisplayed()
        compose.onNodeWithText("0:42 · 2 layers").assertIsDisplayed()
        compose.onNodeWithText("48 kHz").assertIsSelected()
        capture(*ENGLISH)
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h740dp-xhdpi")
    fun exportAt360dpInPolish() {
        polish()
        showExport()
        assertOnlyASoundsOptions()
        compose.onNodeWithText("44,1 kHz").assertIsDisplayed()
        capture(*POLISH)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun tabletExport() {
        english()
        showExport(tablet = true)
        assertOnlyASoundsOptions()
        compose.onNodeWithText("WAV · 48 kHz · stereo").assertIsDisplayed()
        capture(*ENGLISH)
    }

    @Test
    @Config(qualifiers = "pl-w1280dp-h800dp-land-mdpi")
    fun tabletExportInPolish() {
        polish()
        showExport(tablet = true)
        assertOnlyASoundsOptions()
        capture(*POLISH)
    }

    /** The rate changes the estimate, and nothing of the video's settings. */
    @Test
    fun aSampleRateIsChosen() {
        english()
        var chosen by mutableStateOf(settings)
        compose.setContent { ClipraTheme { Export(chosen) { chosen = it } } }

        compose.onNodeWithText("44.1 kHz").performClick()

        assertEquals(settings.copy(soundRate = 44_100), chosen)
        compose.onNodeWithText("44.1 kHz").assertIsSelected()
        compose.onNodeWithTag("estimate").assertTextEquals("~7.4 MB")
        compose.onNodeWithText("1.4 Mbps · WAV").assertIsDisplayed()
    }

    @Test
    fun progress() {
        english()
        showProgress(running)
        compose.onNodeWithText("0:12 of 0:42").assertIsDisplayed()
        compose.onNodeWithText("WAV · 48 kHz · stereo · from originals").assertIsDisplayed()
        capture(*ENGLISH)
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h740dp-xhdpi")
    fun progressAt360dpInPolish() {
        polish()
        showProgress(running)
        compose.onNodeWithText("0:12 z 0:42").assertIsDisplayed()
        capture(*POLISH)
    }

    @Test
    fun finishedBeforeAd2() {
        english()
        showProgress(done, finished = true)
        compose.onNodeWithText("0:42 of 0:42").assertIsDisplayed()
        compose.onNodeWithText("Saved to Music/Clipra").assertIsDisplayed()
        compose.onNodeWithText("Listen to your sound").assertIsDisplayed()
        capture(*ENGLISH)
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h740dp-xhdpi")
    fun finishedBeforeAd2At360dpInPolish() {
        polish()
        showProgress(done, finished = true)
        capture(*POLISH)
    }

    /** Each failure's reason, one after the other on one screen. */
    @Test
    fun aFailureSpeaksOfTheSound() {
        assertFailures(
            ExportFailure.MissingMedia to
                "A clip's sound can't be read any more. Check the clips marked as missing.",
            ExportFailure.Storage to
                "There is not enough space to save the sound. Free some space and try again.",
            ExportFailure.Unsupported to "Something went wrong while exporting. Try again.",
            ExportFailure.Other to "Something went wrong while exporting. Try again.",
        )
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h740dp-xhdpi")
    fun aFailureSpeaksOfTheSoundInPolish() {
        assertFailures(
            ExportFailure.MissingMedia to "Nie da się już odczytać dźwięku z klipu. " +
                "Sprawdź klipy oznaczone jako brakujące.",
            ExportFailure.Storage to
                "Brakuje miejsca na dźwięk. Zwolnij trochę miejsca i spróbuj ponownie.",
        )
    }

    private fun assertFailures(vararg texts: Pair<ExportFailure, String>) {
        var failure by mutableStateOf(ExportFailure.Other)
        compose.setContent {
            ClipraTheme {
                ExportProgressScreen(
                    state = ExportState.Failed("lisbon", failure, soundOnly = true),
                    onKeepEditing = {},
                    onPause = {},
                    onResume = {},
                    onCancel = {},
                )
            }
        }
        for ((reason, text) in texts) {
            failure = reason
            compose.onNodeWithTag("failure").assertTextEquals(text)
            compose.assertNoTextCut()
        }
    }

    /** A sound's size is 0 × 0: its Saved screen shows a square to play it in. */
    @Test
    fun saved() {
        english()
        showSaved()
        compose.onNodeWithText("0:42 · 8.1 MB").assertIsDisplayed()
        compose.onNodeWithText("WAV · 44.1 kHz · stereo").assertIsDisplayed()
        compose.onNodeWithTag("play").assertIsDisplayed()
        compose.onNodeWithText("Open").assertIsDisplayed()
        capture(*ENGLISH)
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h740dp-xhdpi")
    fun savedAt360dpInPolish() {
        polish()
        showSaved()
        compose.onNodeWithText("Zapisano w Music/Clipra").assertIsDisplayed()
        capture(*POLISH)
    }

    @Test
    fun aPlayingSoundCanBePaused() {
        english()
        var playing by mutableStateOf(false)
        compose.setContent {
            ClipraTheme { SoundPlayer(playing, onToggle = { playing = !playing }) }
        }
        compose.onNodeWithContentDescription("Play").assertIsDisplayed()
        compose.onNodeWithTag("play").performClick()
        compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
        compose.onNodeWithTag("play").performClick()
        compose.onNodeWithContentDescription("Play").assertIsDisplayed()
    }

    /** Apps that take videos only would not offer themselves for a sound, and the other way. */
    @Test
    fun shareAndOpenSendASound() {
        english()
        val app = ApplicationProvider.getApplicationContext<Application>()
        showSaved(onShare = { shareSaved(app, done) }, onOpen = { openSaved(app, done) })

        compose.onNodeWithTag("share").performClick()
        val chooser = shadowOf(app).nextStartedActivity
        // The sheet reads the file's name through its own grant.
        assertEquals(Uri.parse(done.uri), chooser.clipData!!.getItemAt(0).uri)
        assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        @Suppress("DEPRECATION")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals("audio/x-wav", send.type)
        @Suppress("DEPRECATION")
        assertEquals(Uri.parse(done.uri), send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))

        compose.onNodeWithText("Open").performClick()
        val view = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, view.action)
        assertEquals("audio/x-wav", view.type)
        assertEquals(Uri.parse(done.uri), view.data)
    }

    @Test
    fun theNotificationsSpeakOfTheSound() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        fun title(state: ExportState) = app.getString(notificationTitle(state))
        assertEquals("Exporting your sound", title(running))
        assertEquals("Export paused", title(running.copy(paused = true)))
        assertEquals("Saved to Music/Clipra", title(done))
        assertEquals("Exporting your video", title(running.copy(soundOnly = false)))
        assertEquals("Saved to Gallery", title(done.copy(soundOnly = false)))
    }

    @Test
    fun missingMedia() {
        english()
        showLeftOut()
        compose.onNodeWithText("The sound would be made without them.", substring = true)
            .assertIsDisplayed()
        compose.onNode(isDialog()).captureRoboImage(roborazziOptions = options)
    }

    @Test
    @Config(qualifiers = "pl-w360dp-h740dp-xhdpi")
    fun missingMediaAt360dpInPolish() {
        polish()
        showLeftOut()
        compose.onNodeWithText("Dźwięk powstanie bez nich.", substring = true).assertIsDisplayed()
        compose.assertNoTextCut()
        compose.onNode(isDialog()).captureRoboImage(roborazziOptions = options)
    }

    private fun showLeftOut() {
        val clip = LeftOutClip("a", ClipType.Audio, 2, 0, 42_000_000, "tram", "tram.mp4")
        compose.setContent {
            ClipraTheme {
                LeftOutDialog(
                    clips = listOf(clip),
                    onExportAnyway = {},
                    onCancel = {},
                    onFind = {},
                    soundOnly = true,
                )
            }
        }
    }

    private companion object {
        /** What a video export's screens say. */
        val ENGLISH = arrayOf("video", "gallery", "frame", "fps", "cover")
        val POLISH = arrayOf("film", "galeri", "klat", "kl./s", "okładk")
    }
}
