package tech.idct.clipra.feature.editor.tablet

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.designsystem.ClipraTheme
import tech.idct.clipra.core.model.AspectRatio
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.feature.editor.EditorCallbacks
import tech.idct.clipra.feature.editor.EditorUiState
import tech.idct.clipra.feature.editor.timeline.LayerHeaderActions
import tech.idct.clipra.feature.editor.timeline.TimelineActions
import java.util.Locale

/**
 * Snap, Ripple and the zoom stay in view beside the scrolling tools, at the narrowest and the
 * widest tablet widths, in English and Polish (#357).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-land-mdpi")
class TabletToolbarTest {
    @get:Rule
    val compose = createComposeRule()

    private val sec = 1_000_000L

    private val project = Project(
        id = "lisbon",
        name = "Lisbon weekend",
        format = Format(ratio = AspectRatio.Landscape16x9, resolution = Resolution.UHD),
        media = listOf(
            MediaAsset(
                "sunset",
                "content://sunset",
                MediaKind.Video,
                "sunset.mp4",
                durationUs = 9 * sec,
                width = 1920,
                height = 1080,
                hasAudio = true,
            ),
        ),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip(
                        id = "v",
                        type = ClipType.Video,
                        startUs = 0,
                        durationUs = 9 * sec,
                        source = MediaRef("sunset", 0, 9 * sec),
                    ),
                ),
            ),
        ),
    )

    private val callbacks = EditorCallbacks(
        onClose = {}, onExport = {}, onTool = {}, onPlayPause = {}, onUndo = {}, onRedo = {},
        onPickVisual = {}, onPickAudio = {}, onPickReplacement = {}, onSplit = {},
        onDuplicate = {}, onDelete = {}, onFreeze = {}, onExtract = {}, onLayers = {},
        onCrop = {}, onDismissMessage = {},
        timeline = TimelineActions({}, {}, {}, { _, _, _ -> }, { _, _, _ -> }, {}),
        onStepFrame = {},
    )

    private val actions = TabletEditorActions(
        onAddMedia = {},
        onSnap = {},
        onRipple = {},
        onAddLayer = {},
        onStabilize = {},
        layers = LayerHeaderActions(
            onHidden = { _, _ -> },
            onMuted = { _, _ -> },
            onLocked = { _, _ -> },
        ),
        inspector = InspectorActions(
            onTransform = { _, _ -> },
            onBlend = { _, _, _ -> },
            onColor = { _, _ -> },
            onAutoColor = {},
            onPasteColor = {},
            onAudio = { _, _ -> },
            onNormalize = { _, _ -> },
            onSpeed = { _, _ -> },
            onAnimation = { _, _ -> },
            effectName = { type -> type.replaceFirstChar { it.uppercase() } },
        ),
    )

    private fun staysInView(language: String, lastTool: String, fontScale: Float = 1f) {
        Locale.setDefault(Locale.forLanguageTag(language))
        val state = EditorUiState(project = project, loaded = true, selectedClipId = "v")
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                ClipraTheme {
                    TabletEditorScreen(
                        state = state,
                        playing = false,
                        callbacks = callbacks,
                        actions = actions,
                        preview = {},
                    )
                }
            }
        }
        listOf("snap", "ripple", "zoom").forEach { assertWhole(it) }
        compose.onNodeWithTag("tool:$lastTool").performScrollTo()
        listOf("snap", "ripple", "zoom").forEach { assertWhole(it) }
    }

    /** Nothing of the node is clipped: by the scrolling tools or by the window. */
    private fun assertWhole(tag: String) {
        val node = compose.onNodeWithTag(tag, useUnmergedTree = true)
        val whole = node.getUnclippedBoundsInRoot()
        val shown = node.getBoundsInRoot()
        assertEquals("$tag left", whole.left.value, shown.left.value, 0.5f)
        assertEquals("$tag right", whole.right.value, shown.right.value, 0.5f)
    }

    @Test
    fun inEnglish() = staysInView("en-US", "Adjustment clip")

    @Test
    @Config(qualifiers = "pl-w1280dp-h800dp-land-mdpi")
    fun inPolish() = staysInView("pl-PL", "Klip korekcji")

    @Test
    @Config(qualifiers = "w840dp-h600dp-land-mdpi")
    fun onTheNarrowestTablet() = staysInView("en-US", "Adjustment clip")

    @Test
    @Config(qualifiers = "pl-w840dp-h600dp-land-mdpi")
    fun onTheNarrowestTabletInPolishAtLargeText() = staysInView("pl-PL", "Klip korekcji", 1.3f)
}
