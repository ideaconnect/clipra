package tech.idct.clipra.feature.effects.cutout

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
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
import tech.idct.clipra.core.model.Behind
import tech.idct.clipra.core.model.ChromaKey
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Cutout
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.TextColors
import tech.idct.clipra.feature.effects.assertNoTextCut
import java.util.Locale

/** The Cutout board on sunset.mp4 (L3), with the design's values (design/screens/phone/Cutout.png). */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi")
class CutoutScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private fun clip(id: String) = Clip(
        id = id,
        type = ClipType.Video,
        startUs = 0,
        durationUs = 9_200_000,
        source = MediaRef(id, 0, 9_200_000),
    )

    private val project = Project(
        id = "lisbon",
        name = "Lisbon weekend",
        media = listOf(
            MediaAsset("sunset", "content://1", MediaKind.Video, "sunset.mp4", 0, 1080, 1920),
        ),
        layers = listOf(
            Layer("L1", clips = listOf(clip("beach"))),
            Layer("L2", clips = listOf(clip("tram"))),
            Layer("L3", clips = listOf(clip("sunset").copy(cutout = Cutout()))),
        ),
    )

    private val picked = mutableListOf<Cutout>()
    private var removed = 0
    private var retried = 0
    private val chroma = mutableListOf<Boolean>()
    private val picks = mutableListOf<Pair<Float, Float>>()

    /** A studio take: a green screen with a person-coloured block in the middle. */
    private val studio: Bitmap = Bitmap.createBitmap(90, 160, Bitmap.Config.ARGB_8888).apply {
        eraseColor(android.graphics.Color.rgb(59, 179, 74))
        Canvas(this).drawRect(
            30f,
            50f,
            60f,
            160f,
            Paint().apply { color = android.graphics.Color.rgb(200, 140, 105) },
        )
    }

    private fun show(
        cutout: Cutout = Cutout(),
        search: PersonSearch = PersonSearch.Found,
        locale: Locale = Locale.US,
        picking: Boolean = false,
        layout: WindowLayout = WindowLayout.Phone,
    ) {
        Locale.setDefault(locale)
        val state = CutoutUiState(
            project = project,
            clip = project.findClip("sunset")!!.second.copy(cutout = cutout),
            loaded = true,
            search = search,
            original = studio,
        )
        compose.setContent {
            ClipraTheme {
                CompositionLocalProvider(LocalWindowLayout provides layout) {
                    CutoutScreen(
                        state = state,
                        cutout = cutout,
                        actions = CutoutActions(
                            onBack = {},
                            onLive = {},
                            onCutout = { picked += it },
                            onRemove = { removed++ },
                            onChroma = { chroma += it },
                            onPick = { x, y ->
                                picks += x to y
                                0xFF2F4FE0
                            },
                            onRetry = { retried++ },
                        ),
                        preview = {},
                        initialPicking = picking,
                    )
                }
            }
        }
    }

    private val options = RoborazziOptions(
        compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0.001f),
    )

    @Test
    fun personFound() {
        show()
        compose.onNodeWithText("sunset.mp4 · L3 · AI person cutout").assertExists()
        compose.onNodeWithText("Person found").assertExists()
        compose.onNodeWithTag("behind:LayerBelow").assertIsSelected()
        compose.onNodeWithText("40").assertExists()
        compose.onNodeWithText("70").assertExists()
        compose.onRoot().captureRoboImage(roborazziOptions = options)

        compose.onNodeWithTag("behind:Blur").performClick()
        compose.onNodeWithTag("cutout-remove").performClick()
        assertEquals(listOf(Cutout(Behind.Blur)), picked)
        assertEquals(1, removed)
    }

    @Test
    fun findingPeopleWithAColourBehind() {
        show(Cutout(Behind.Color, color = TextColors.BLUE), PersonSearch.Finding(0.4f))
        compose.onNodeWithText("Finding people 40%").assertExists()
        compose.onNodeWithTag("swatch:${TextColors.BLUE}").assertIsSelected()
        compose.onRoot().captureRoboImage(roborazziOptions = options)
        compose.onNodeWithTag("swatch:${TextColors.WHITE}").performClick()
        assertEquals(TextColors.WHITE, picked.single().color)
    }

    @Test
    fun noPersonFound() {
        show(search = PersonSearch.NotFound)
        compose.onNodeWithText("No person found").assertExists()
    }

    /** Every label fits in Polish (#76). */
    @Test
    @Config(qualifiers = "pl-w390dp-h844dp-xhdpi")
    fun personFoundInPolish() {
        show(Cutout(Behind.Color), locale = Locale.forLanguageTag("pl-PL"))
        compose.onNodeWithText("Znaleziono osobę").assertExists()
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    // A search that failed (#500). The design has no such state.

    @Test
    fun aFailedSearch() {
        show(search = PersonSearch.Failed)
        compose.onNodeWithText("Couldn't find people").assertExists()
        compose.onNodeWithText("Couldn't read this clip to find people in it.").assertExists()
        compose.onRoot().captureRoboImage(roborazziOptions = options)

        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, retried)
    }

    @Test
    @Config(qualifiers = "pl-w390dp-h844dp-xhdpi")
    fun aFailedSearchInPolish() {
        show(search = PersonSearch.Failed, locale = Locale.forLanguageTag("pl-PL"))
        compose.onNodeWithText("Nie udało się znaleźć osób").assertExists()
        compose.onNodeWithText("Nie udało się odczytać tego klipu, by znaleźć w nim osoby.")
            .assertExists()
        compose.onNodeWithText("Spróbuj ponownie").assertExists()
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun aFailedSearchOnATablet() {
        show(search = PersonSearch.Failed, layout = WindowLayout.Tablet)
        compose.onNodeWithTag("cutout-retry").assertIsDisplayed()
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }

    /** A small phone, in Polish: the message and Try again need no scrolling. */
    @Test
    @Config(qualifiers = "pl-w360dp-h640dp-xhdpi")
    fun aFailedSearchOnASmallPhone() {
        show(search = PersonSearch.Failed, locale = Locale.forLanguageTag("pl-PL"))

        val retry = compose.onNodeWithTag("cutout-retry")
        retry.assertIsDisplayed()
        val node = retry.fetchSemanticsNode()
        assertEquals("All of Try again", node.size.height.toFloat(), node.boundsInRoot.height, 1f)
        retry.performClick()
        assertEquals(1, retried)
        compose.assertNoTextCut(tag = "cutout-search")
        compose.assertNoTextCut(tag = "cutout-failed")
    }

    @Test
    fun aKeyedClipSaysNothingOfAFailedSearch() {
        show(Cutout(key = ChromaKey()), PersonSearch.Failed)
        compose.onNodeWithText("Keyed").assertExists()
        compose.onNodeWithTag("cutout-failed").assertDoesNotExist()
        compose.onNodeWithTag("cutout-retry").assertDoesNotExist()
    }

    // Chroma key (#51).

    @Test
    fun chromaKey() {
        show(Cutout(key = ChromaKey()))
        compose.onNodeWithText("sunset.mp4 · L3 · chroma key").assertExists()
        compose.onNodeWithText("Keyed").assertExists()
        compose.onNodeWithTag("key-hex").assertTextEquals("#3BB34A")
        compose.onNodeWithText("42").assertExists()
        compose.onNodeWithText("18").assertExists()
        compose.onNodeWithText("60").assertExists()
        compose.onNodeWithTag("cutout-original").assertExists()
        compose.onRoot().captureRoboImage(roborazziOptions = options)
        compose.onNodeWithText("Remove background (AI)").performClick()
        assertEquals(listOf(false), chroma)
    }

    @Test
    fun theEyedropperPicksFromTheOriginal() {
        show(Cutout(key = ChromaKey()), picking = true)
        compose.onNodeWithTag("cutout-picking").assertExists()
        compose.onRoot().captureRoboImage(roborazziOptions = options)
        compose.onNodeWithContentDescription("Tap the color to key out").performClick()
        // The middle of the picture, and its colour becomes the key.
        assertEquals(0.5f, picks.single().first, 0.01f)
        assertEquals(0.5f, picks.single().second, 0.01f)
        assertEquals(0xFF2F4FE0, picked.single().key!!.color)
        compose.onNodeWithTag("cutout-picking").assertDoesNotExist()
    }

    @Test
    fun switchingToChromaKey() {
        show()
        compose.onNodeWithText("Chroma key").performClick()
        assertEquals(listOf(true), chroma)
        compose.onNodeWithTag("cutout-original").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "pl-w390dp-h844dp-xhdpi")
    fun chromaKeyInPolish() {
        show(Cutout(key = ChromaKey()), locale = Locale.forLanguageTag("pl-PL"))
        compose.onNodeWithText("Kluczowane").assertExists()
        compose.onRoot().captureRoboImage(roborazziOptions = options)
    }
}
