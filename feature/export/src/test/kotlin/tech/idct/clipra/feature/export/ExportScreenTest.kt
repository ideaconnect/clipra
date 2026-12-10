package tech.idct.clipra.feature.export

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.designsystem.ClipraTheme
import tech.idct.clipra.core.designsystem.adaptive.LocalWindowLayout
import tech.idct.clipra.core.designsystem.adaptive.WindowLayout
import tech.idct.clipra.core.model.AspectRatio
import tech.idct.clipra.core.model.CaptionSpec
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.FrameRate
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.core.model.Word
import tech.idct.clipra.core.model.export.CaptionMode
import tech.idct.clipra.core.model.export.ExportExtra
import tech.idct.clipra.core.model.export.ExportQuality
import tech.idct.clipra.core.model.export.ExportSettings
import tech.idct.clipra.core.model.export.VideoCodec
import java.util.Locale

/** Export (design/screens/phone/Export.png): 42 s, 9:16, six layers, AV1 not on this phone. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi")
class ExportScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private var pro = 0

    private val project = Project(
        id = "lisbon",
        name = "Lisbon weekend",
        layers = (1..6).map { n ->
            Layer(
                "L$n",
                clips = if (n ==
                    1
                ) {
                    listOf(Clip("c", ClipType.Photo, 0, 42_000_000))
                } else {
                    emptyList()
                },
            )
        },
    )

    /** The board's Also save: Cover .jpg and Project .otio. */
    private val designSettings =
        ExportSettings(extras = setOf(ExportExtra.Cover, ExportExtra.Project))

    /** The cover frame beside the project's name, in the board's sunset colour. */
    private val cover = Bitmap.createBitmap(36, 64, Bitmap.Config.ARGB_8888)
        .apply { eraseColor(Color.rgb(107, 77, 122)) }

    @Test
    fun exportWithoutAv1() {
        Locale.setDefault(Locale.US)
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = project,
                    settings = designSettings,
                    support = EncoderSupport(codecs = setOf(VideoCodec.H264, VideoCodec.HEVC)),
                    onChange = {},
                    onExport = {},
                    onBack = {},
                    ads = ExportAdsLine(proPrice = "10,00 zł", onPro = { pro++ }),
                    preview = ExportPreview(cover = cover),
                )
            }
        }
        compose.onNodeWithTag("estimate").assertTextEquals("~64.3 MB")
        compose.onNodeWithTag("codec:AV1").assertIsNotEnabled()
        compose.onNodeWithText("Remove for 10,00 zł", substring = true).assertExists()
        compose.onRoot().captureRoboImage(
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
            ),
        )
        compose.onNodeWithTag("export-ads-line").performClick()
        assertEquals(1, pro)
    }

    /** With the system font at 200% (#75), Export to Gallery stays on screen. */
    @Test
    fun exportWithLargeFonts() {
        Locale.setDefault(Locale.US)
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                ClipraTheme {
                    ExportScreen(
                        project = project,
                        settings = ExportSettings(),
                        support = EncoderSupport(),
                        onChange = {},
                        onExport = {},
                        onBack = {},
                        ads = ExportAdsLine(proPrice = "10,00 zł", onPro = {}),
                    )
                }
            }
        }
        compose.onNodeWithTag("export-to-gallery").assertIsDisplayed()
        compose.onRoot().captureRoboImage(
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
            ),
        )
    }

    /** The design state in Polish, to see that every label fits (#76). */
    @Test
    @Config(qualifiers = "pl-w390dp-h844dp-xhdpi")
    fun exportWithoutAv1InPolish() {
        Locale.setDefault(Locale.forLanguageTag("pl-PL"))
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = project,
                    settings = designSettings,
                    support = EncoderSupport(codecs = setOf(VideoCodec.H264, VideoCodec.HEVC)),
                    onChange = {},
                    onExport = {},
                    onBack = {},
                    ads = ExportAdsLine(proPrice = "10,00 zł", onPro = { pro++ }),
                )
            }
        }
        compose.onRoot().captureRoboImage(
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
            ),
        )
    }

    @Test
    fun proUsersReadNothingAboutAds() {
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = project,
                    settings = ExportSettings(),
                    support = EncoderSupport(codecs = setOf(VideoCodec.H264)),
                    onChange = {},
                    onExport = {},
                    onBack = {},
                    ads = null,
                )
            }
        }
        compose.onNodeWithTag("export-ads-line").assertDoesNotExist()
    }

    @Test
    fun withoutAPriceNoneIsMadeUp() {
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = project,
                    settings = ExportSettings(),
                    support = EncoderSupport(codecs = setOf(VideoCodec.H264)),
                    onChange = {},
                    onExport = {},
                    onBack = {},
                    ads = ExportAdsLine(proPrice = null, onPro = {}),
                )
            }
        }
        compose.onNodeWithText("Remove them with Clipra Pro", substring = true).assertExists()
    }

    /** Also save (#59): chips add and remove extras; captions and sound only when there are any. */
    @Test
    fun alsoSaveTogglesTheExtras() {
        val changes = mutableListOf<ExportSettings>()
        var settings by mutableStateOf(ExportSettings())
        var withCaptions by mutableStateOf(project)
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = withCaptions,
                    settings = settings,
                    support = EncoderSupport(),
                    onChange = {
                        changes += it
                        settings = it
                    },
                    onExport = {},
                    onBack = {},
                )
            }
        }
        // A photo plays no sound and has no captions.
        compose.onNodeWithTag("extra:Captions").assertDoesNotExist()
        compose.onNodeWithTag("extra:Audio").assertDoesNotExist()
        compose.onNodeWithTag("extra:Cover").performScrollTo().performClick()
        assertEquals(setOf(ExportExtra.Cover), changes.last().extras)
        compose.onNodeWithTag("extra:Cover").assertIsSelected()
        compose.onNodeWithTag("extra:Project").performClick()
        compose.onNodeWithTag("extra:Cover").performClick()
        assertEquals(setOf(ExportExtra.Project), changes.last().extras)

        // With captions, the .srt is offered; as a separate file it is on and fixed.
        withCaptions = project.copy(
            layers = project.layers.take(1) + Layer(
                "L2",
                clips = listOf(
                    Clip(
                        "cap",
                        ClipType.Caption,
                        0,
                        1_000_000,
                        caption = CaptionSpec(listOf(Word("Lisbon", 0, 1_000_000))),
                    ),
                ),
            ),
        )
        compose.onNodeWithTag("extra:Captions").performScrollTo().assertIsNotSelected()
        settings = settings.copy(captions = CaptionMode.Srt)
        compose.onNodeWithTag("extra:Captions").assertIsSelected().assertIsNotEnabled()
    }

    /**
     * Export whose settings change as the view model applies them; [changes] lists each, and
     * [exports] the settings each Export to Gallery tap starts with.
     */
    private fun exportWith(
        start: ExportSettings,
        changes: MutableList<ExportSettings>,
        exports: MutableList<ExportSettings> = mutableListOf(),
    ): (ExportSettings) -> Unit {
        var settings by mutableStateOf(start)
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = project,
                    settings = settings,
                    support = EncoderSupport(),
                    onChange = {
                        changes += it
                        settings = it
                    },
                    onExport = { exports += settings },
                    onBack = {},
                )
            }
        }
        return { settings = it }
    }

    /** Custom bitrate (#333) starts from the number on the rate line, to one decimal. */
    @Test
    fun customBitrateStartsFromTheRateLine() {
        Locale.setDefault(Locale.US)
        val changes = mutableListOf<ExportSettings>()
        val show = exportWith(
            ExportSettings(
                resolution = Resolution.HD,
                codec = VideoCodec.AV1,
                quality = ExportQuality.Smaller,
            ),
            changes,
        )
        // 7.5 × 0.6 × 0.5 = 2.25, shown as 2.3.
        compose.onNodeWithText("2.3 Mbps · AV1").assertExists()
        compose.onNodeWithTag("custom-mbps").assertDoesNotExist()
        compose.onNodeWithTag("custom-bitrate").performScrollTo().assertIsOff().performClick()
        assertEquals(2.3, changes.last().customMbps)
        assertEquals(ExportQuality.Smaller, changes.last().quality)
        compose.onNodeWithTag("custom-bitrate").assertIsOn()
        compose.onNodeWithTag("custom-mbps").assertTextEquals("2.3")
        compose.onNodeWithText("Smaller").assertIsNotSelected()

        // 7.5 × 1.5 (60 fps) × 0.6 × 0.6 = 4.05, shown as 4.1.
        show(
            ExportSettings(
                resolution = Resolution.HD,
                frameRate = FrameRate.Fps60,
                codec = VideoCodec.HEVC,
                quality = ExportQuality.Smaller,
            ),
        )
        compose.onNodeWithText("4.1 Mbps · HEVC").assertExists()
        compose.onNodeWithTag("custom-bitrate").performScrollTo().performClick()
        assertEquals(4.1, changes.last().customMbps)
        compose.onNodeWithTag("custom-mbps").assertTextEquals("4.1")
        compose.onNodeWithText("4.1 Mbps · HEVC").assertExists()
    }

    /**
     * A typed bitrate is applied as it is typed, with a comma or a dot, and held within 0.5 to
     * 200 Mbps; the typed text stays until Done.
     */
    @Test
    fun aTypedBitrateIsAppliedAsItIsTyped() {
        Locale.setDefault(Locale.US)
        val changes = mutableListOf<ExportSettings>()
        exportWith(ExportSettings(customMbps = 12.0), changes)
        val field = compose.onNodeWithTag("custom-mbps").performScrollTo()
        field.performTextReplacement("35,5")
        assertEquals(35.5, changes.last().customMbps)
        compose.onNodeWithText("35.5 Mbps · H.264").assertExists()
        field.assertTextEquals("35,5")
        field.performImeAction()
        field.assertTextEquals("35.5")

        field.performTextReplacement("1000")
        assertEquals(200.0, changes.last().customMbps)
        field.assertTextEquals("1000")
        field.performImeAction()
        field.assertTextEquals("200.0")
        compose.onNodeWithText("200.0 Mbps · H.264").assertExists()
    }

    @Test
    fun aTextThatIsNotANumberChangesNothing() {
        Locale.setDefault(Locale.US)
        val changes = mutableListOf<ExportSettings>()
        exportWith(ExportSettings(customMbps = 12.0), changes)
        val field = compose.onNodeWithTag("custom-mbps").performScrollTo()
        listOf("NaN", "fast", "Infinity", "").forEach { typed ->
            field.performTextReplacement(typed)
            field.performImeAction()
            assertEquals(typed, emptyList<ExportSettings>(), changes)
            field.assertTextEquals("12.0")
        }
    }

    /** A stored bitrate is kept until it is typed again, and shown held within its range. */
    @Test
    fun aStoredBitrateOutOfRangeShowsHeld() {
        Locale.setDefault(Locale.US)
        val changes = mutableListOf<ExportSettings>()
        exportWith(ExportSettings(customMbps = 1000.0), changes)
        compose.onNodeWithTag("custom-mbps").assertTextEquals("200.0")
        compose.onNodeWithText("200.0 Mbps · H.264").assertExists()
        compose.onNodeWithTag("custom-mbps").performScrollTo().performClick().performImeAction()
        assertEquals(emptyList<ExportSettings>(), changes)
    }

    /** A preset, or the switch turned off, ends the custom bitrate. */
    @Test
    fun aPresetEndsTheCustomBitrate() {
        Locale.setDefault(Locale.US)
        val changes = mutableListOf<ExportSettings>()
        val show = exportWith(ExportSettings(customMbps = 30.0), changes)
        compose.onNodeWithTag("custom-bitrate").assertIsOn()
        compose.onNodeWithText("Recommended").assertIsNotSelected()
        compose.onNodeWithText("High").performScrollTo().performClick()
        assertEquals(null, changes.last().customMbps)
        assertEquals(ExportQuality.High, changes.last().quality)
        compose.onNodeWithText("High").assertIsSelected()
        compose.onNodeWithTag("custom-bitrate").assertIsOff()
        compose.onNodeWithTag("custom-mbps").assertDoesNotExist()

        // Off, the preset under it is back.
        show(ExportSettings(quality = ExportQuality.Smaller, customMbps = 30.0))
        compose.onNodeWithTag("custom-bitrate").performScrollTo().performClick()
        assertEquals(ExportSettings(quality = ExportQuality.Smaller), changes.last())
        compose.onNodeWithText("Smaller").assertIsSelected()
    }

    /** Typed without Done, a bitrate is already applied, so a preset tap still ends it. */
    @Test
    fun aPresetTappedAfterTypingEndsTheCustomBitrate() {
        Locale.setDefault(Locale.US)
        val changes = mutableListOf<ExportSettings>()
        exportWith(ExportSettings(customMbps = 12.0), changes)
        compose.onNodeWithTag("custom-mbps").performScrollTo().performTextReplacement("50")
        compose.onNodeWithText("High").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(ExportSettings(quality = ExportQuality.High), changes.last())
        compose.onNodeWithText("High").assertIsSelected()
        compose.onNodeWithTag("custom-bitrate").assertIsOff()
        compose.onNodeWithTag("custom-mbps").assertDoesNotExist()
    }

    /** Typed without Done, a bitrate does not turn the switch on again once it is off. */
    @Test
    fun theSwitchTurnedOffAfterTypingEndsTheCustomBitrate() {
        Locale.setDefault(Locale.US)
        val changes = mutableListOf<ExportSettings>()
        exportWith(ExportSettings(customMbps = 12.0), changes)
        compose.onNodeWithTag("custom-mbps").performScrollTo().performTextReplacement("50")
        compose.onNodeWithTag("custom-bitrate").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(ExportSettings(), changes.last())
        compose.onNodeWithTag("custom-bitrate").assertIsOff()
        compose.onNodeWithTag("custom-mbps").assertDoesNotExist()
    }

    /** Export to Gallery right after typing, without Done, exports the typed bitrate, held. */
    @Test
    fun exportAfterTypingTakesTheTypedBitrate() {
        Locale.setDefault(Locale.US)
        val changes = mutableListOf<ExportSettings>()
        val exports = mutableListOf<ExportSettings>()
        exportWith(ExportSettings(customMbps = 12.0), changes, exports)
        val field = compose.onNodeWithTag("custom-mbps").performScrollTo()
        field.performTextReplacement("50")
        compose.onNodeWithTag("export-to-gallery").performClick()
        assertEquals(50.0, exports.last().customMbps)

        field.performTextReplacement("0,1")
        compose.onNodeWithTag("export-to-gallery").performClick()
        assertEquals(0.5, exports.last().customMbps)
        assertEquals(2, exports.size)
    }

    /** The design state with a custom bitrate: everything fits (#333). */
    @Test
    fun customBitrate() {
        Locale.setDefault(Locale.US)
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = project,
                    settings = designSettings.copy(customMbps = 14.4),
                    support = EncoderSupport(codecs = setOf(VideoCodec.H264, VideoCodec.HEVC)),
                    onChange = {},
                    onExport = {},
                    onBack = {},
                    ads = ExportAdsLine(proPrice = "10,00 zł", onPro = {}),
                    preview = ExportPreview(cover = cover),
                )
            }
        }
        compose.onNodeWithTag("custom-mbps").assertTextEquals("14.4")
        compose.assertNoTextCut()
        compose.onRoot().captureRoboImage(
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
            ),
        )
    }

    /** A project saved with a custom bitrate opens with it, in the Polish number format. */
    @Test
    @Config(qualifiers = "pl-w390dp-h844dp-xhdpi")
    fun customBitrateInPolish() {
        Locale.setDefault(Locale.forLanguageTag("pl-PL"))
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = project,
                    settings = designSettings.copy(customMbps = 14.4),
                    support = EncoderSupport(codecs = setOf(VideoCodec.H264, VideoCodec.HEVC)),
                    onChange = {},
                    onExport = {},
                    onBack = {},
                    ads = ExportAdsLine(proPrice = "10,00 zł", onPro = {}),
                    preview = ExportPreview(cover = cover),
                )
            }
        }
        compose.onNodeWithTag("custom-bitrate").assertIsOn()
        compose.onNodeWithTag("custom-mbps").assertTextEquals("14,4")
        compose.onNodeWithText("14,4 Mb/s · H.264").assertExists()
        compose.assertNoTextCut()
        compose.onRoot().captureRoboImage(
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
            ),
        )
    }

    /**
     * Export on a tablet (#70, design/screens/tablet/TabletExport.png): the cover large over the
     * filmstrip and Also save, the options, estimate and Export to Gallery beside.
     */
    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun tabletExport() {
        Locale.setDefault(Locale.US)
        val covers = mutableListOf<Long>()
        val frame = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.rgb(107, 77, 122)) }
        val wide = project.copy(format = Format(ratio = AspectRatio.Landscape16x9))
        compose.setContent {
            CompositionLocalProvider(LocalWindowLayout provides WindowLayout.Tablet) {
                ClipraTheme {
                    ExportScreen(
                        project = wide,
                        settings = ExportSettings(
                            extras = setOf(ExportExtra.Captions, ExportExtra.Cover),
                            coverUs = 7_120_000,
                        ),
                        support = EncoderSupport(),
                        onChange = {},
                        onExport = {},
                        onBack = {},
                        ads = ExportAdsLine(proPrice = "10,00 zł", onPro = {}),
                        preview = ExportPreview(
                            cover = frame,
                            strip = List(12) { frame },
                            coverUs = 7_120_000,
                            onCover = { covers += it },
                        ),
                    )
                }
            }
        }
        compose.onNodeWithText("1920 × 1080 · 30 fps").assertExists()
        compose.onNodeWithText("00:07.12").assertExists()
        compose.assertNoTextCut()
        compose.onRoot().captureRoboImage(
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
            ),
        )
        compose.onNodeWithTag("export-strip").performClick()
        assertEquals(1, covers.size)
    }

    /** As [tabletExport], in Polish (#345): the codec subtitles fit at the fixed 380 dp column. */
    @Test
    @Config(qualifiers = "pl-w1280dp-h800dp-land-mdpi")
    fun tabletExportInPolish() {
        Locale.setDefault(Locale.forLanguageTag("pl-PL"))
        val wide = project.copy(format = Format(ratio = AspectRatio.Landscape16x9))
        compose.setContent {
            CompositionLocalProvider(LocalWindowLayout provides WindowLayout.Tablet) {
                ClipraTheme {
                    ExportScreen(
                        project = wide,
                        settings = ExportSettings(
                            extras = setOf(ExportExtra.Captions, ExportExtra.Cover),
                            coverUs = 7_120_000,
                        ),
                        support = EncoderSupport(),
                        onChange = {},
                        onExport = {},
                        onBack = {},
                        ads = ExportAdsLine(proPrice = "10,00 zł", onPro = {}),
                    )
                }
            }
        }
        compose.assertNoTextCut()
    }

    /**
     * The design state as [exportWithoutAv1], at 360 dp (#345): the codec subtitles and the
     * estimated size are cut there on `main`.
     */
    @Test
    @Config(qualifiers = "w360dp-h740dp-xhdpi")
    fun exportWithoutAv1At360dp() {
        Locale.setDefault(Locale.US)
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = project,
                    settings = designSettings,
                    support = EncoderSupport(codecs = setOf(VideoCodec.H264, VideoCodec.HEVC)),
                    onChange = {},
                    onExport = {},
                    onBack = {},
                    ads = ExportAdsLine(proPrice = "10,00 zł", onPro = {}),
                    preview = ExportPreview(cover = cover),
                )
            }
        }
        compose.assertNoTextCut()
        compose.onRoot().captureRoboImage(
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
            ),
        )
    }

    /**
     * The design state in Polish, at 360 dp, with every codec available (#345): unlike
     * [exportWithoutAv1InPolish], AV1 is on, so its subtitle is "Najmniejsze pliki", not
     * "Niedostępny", and is cut on `main`.
     */
    @Test
    @Config(qualifiers = "pl-w360dp-h740dp-xhdpi")
    fun exportAt360dpInPolish() {
        Locale.setDefault(Locale.forLanguageTag("pl-PL"))
        compose.setContent {
            ClipraTheme {
                ExportScreen(
                    project = project,
                    settings = designSettings,
                    support = EncoderSupport(),
                    onChange = {},
                    onExport = {},
                    onBack = {},
                    ads = ExportAdsLine(proPrice = "10,00 zł", onPro = {}),
                    preview = ExportPreview(cover = cover),
                )
            }
        }
        compose.assertNoTextCut()
        compose.onRoot().captureRoboImage(
            roborazziOptions = RoborazziOptions(
                compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
            ),
        )
    }
}
