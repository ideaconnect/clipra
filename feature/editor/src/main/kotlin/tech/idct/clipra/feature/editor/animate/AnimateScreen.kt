package tech.idct.clipra.feature.editor.animate

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tech.idct.clipra.core.designsystem.ClipraTheme
import tech.idct.clipra.core.designsystem.component.ChipStyle
import tech.idct.clipra.core.designsystem.component.ClipraChip
import tech.idct.clipra.core.designsystem.component.HeaderNavigation
import tech.idct.clipra.core.designsystem.component.ScreenHeader
import tech.idct.clipra.core.designsystem.component.ToolScaffold
import tech.idct.clipra.core.model.Animation
import tech.idct.clipra.core.model.Animations
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.feature.editor.R
import tech.idct.clipra.feature.editor.layers.DoneButton
import tech.idct.clipra.feature.editor.layers.PREVIEW_HEIGHT
import tech.idct.clipra.feature.editor.layers.displayName
import tech.idct.clipra.feature.editor.layers.typeName
import tech.idct.clipra.feature.editor.timeline.formatTimecode
import java.util.Locale

/** What the Animate board can change. */
class AnimateActions(val onDone: () -> Unit, val onAnimation: (Animation) -> Unit)

/**
 * The Animate board (#33, the tablet's Animate tab): how the clip comes in, goes out and moves
 * in a loop; text comes in and goes out letter by letter. Each pick is one edit, shown in the
 * preview.
 */
@Composable
fun AnimateScreen(
    project: Project,
    clip: Clip,
    actions: AnimateActions,
    preview: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = ClipraTheme.colors
    ToolScaffold(
        header = {
            ScreenHeader(
                title = stringResource(R.string.editor_animate_header, displayName(project, clip)),
                subtitle = stringResource(
                    R.string.editor_layers_subtitle,
                    typeName(clip.type),
                    formatTimecode(clip.startUs),
                    formatTimecode(clip.endUs),
                ),
                navigation = HeaderNavigation.Back,
                onNavigate = actions.onDone,
                actions = { DoneButton(actions.onDone) },
            )
        },
        preview = {
            val format = project.format
            Box(
                modifier = Modifier
                    .aspectRatio(
                        format.ratio.width.toFloat() / format.ratio.height,
                        matchHeightConstraintsFirst = true,
                    )
                    .testTag("preview"),
            ) {
                preview()
            }
        },
        controls = { fill ->
            AnimateControls(
                clip = clip,
                onAnimation = actions.onAnimation,
                modifier = fill
                    .verticalScroll(rememberScrollState())
                    .padding(top = 14.dp, bottom = 16.dp),
            )
        },
        previewHeight = PREVIEW_HEIGHT,
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .safeDrawingPadding()
            .testTag("screen:Animate"),
    )
}

/**
 * The Animate board's choices, also the tablet inspector's Animate tab (#69): in, out and, for
 * clips that aren't text, a loop. A picked In or Out shows its Length (#332). [wrap] lays the
 * chips out in rows instead of one scrolling line, as the narrower inspector does.
 */
@Composable
fun AnimateControls(
    clip: Clip,
    onAnimation: (Animation) -> Unit,
    modifier: Modifier = Modifier,
    wrap: Boolean = false,
    inset: Dp = 16.dp,
) {
    val animation = clip.animation ?: Animation()
    val text = clip.type == ClipType.Text || clip.type == ClipType.TextCard
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceRow(
                title = stringResource(R.string.editor_animate_in),
                choices = if (text) Animations.textIn else Animations.clipIn,
                selected = animation.enter,
                onPick = { onAnimation(animation.copy(enter = it)) },
                tag = "animate-in",
                wrap = wrap,
                inset = inset,
            )
            if (animation.enter != null) {
                LengthField(
                    animation = animation,
                    out = false,
                    durationUs = clip.durationUs,
                    onAnimation = onAnimation,
                    tag = "animate-in-length",
                    modifier = Modifier.padding(horizontal = inset),
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ChoiceRow(
                title = stringResource(R.string.editor_animate_out),
                choices = if (text) Animations.textOut else Animations.clipOut,
                selected = animation.exit,
                onPick = { onAnimation(animation.copy(exit = it)) },
                tag = "animate-out",
                wrap = wrap,
                inset = inset,
            )
            if (animation.exit != null) {
                LengthField(
                    animation = animation,
                    out = true,
                    durationUs = clip.durationUs,
                    onAnimation = onAnimation,
                    tag = "animate-out-length",
                    modifier = Modifier.padding(horizontal = inset),
                )
            }
        }
        if (!text) {
            ChoiceRow(
                title = stringResource(R.string.editor_animate_loop),
                choices = Animations.clipLoop,
                selected = animation.loop,
                onPick = { onAnimation(animation.copy(loop = it)) },
                tag = "animate-loop",
                wrap = wrap,
                inset = inset,
            )
        }
    }
}

/** A title and None plus [choices] as chips, the picked one filled. */
@Composable
private fun ChoiceRow(
    title: String,
    choices: List<String>,
    selected: String?,
    onPick: (String?) -> Unit,
    tag: String,
    wrap: Boolean,
    inset: Dp,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = ClipraTheme.typography.sectionLabel,
            color = ClipraTheme.colors.textSecondary,
            modifier = Modifier.padding(horizontal = inset),
        )
        val chips: @Composable () -> Unit = {
            (listOf<String?>(null) + choices).forEach { id ->
                ClipraChip(
                    label = stringResource(animationName(id)),
                    selected = id == selected,
                    onClick = { onPick(id) },
                    selectedStyle = ChipStyle.Light,
                    modifier = Modifier.testTag("$tag:${id ?: "none"}"),
                )
            }
        }
        if (wrap) {
            FlowRow(
                modifier = Modifier
                    .padding(horizontal = inset)
                    .testTag(tag),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                chips()
            }
        } else {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = inset)
                    .testTag(tag),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                chips()
            }
        }
    }
}

/**
 * "Length   0.6 s" under a picked In or Out (#332): how long it plays, the length set or the
 * default. A tap opens the lengths that fit the clip ([Animations.lengthChoices]), none when
 * nothing does; a pick is one edit, kept to the room by [Animations.withLength].
 */
@Composable
private fun LengthField(
    animation: Animation,
    out: Boolean,
    durationUs: Long,
    onAnimation: (Animation) -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
) {
    val colors = ClipraTheme.colors
    val type = ClipraTheme.typography
    val lengthUs = if (out) {
        Animations.exitLengthUs(animation, durationUs)
    } else {
        Animations.enterLengthUs(animation, durationUs)
    }
    val choices = Animations.lengthChoices(animation, out, durationUs)
    var open by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        Surface(
            onClick = { open = true },
            enabled = choices.isNotEmpty(),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .testTag(tag),
            shape = ClipraTheme.shapes.button,
            color = colors.surface,
            contentColor = colors.textPrimary,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.editor_animate_length),
                    style = type.body,
                    color = colors.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = stringResource(R.string.editor_animate_seconds, seconds(lengthUs)),
                    style = type.metaStrong,
                )
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { us ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.editor_animate_seconds, seconds(us))) },
                    onClick = {
                        open = false
                        onAnimation(Animations.withLength(animation, out, us, durationUs))
                    },
                    modifier = Modifier.testTag("$tag:$us"),
                )
            }
        }
    }
}

/** "0.6", or "2.25" for a length set to the hundredth (on the desktop). */
private fun seconds(us: Long) = String.format(
    Locale.getDefault(),
    if (us % 100_000 == 0L) "%.1f" else "%.2f",
    us / 1_000_000.0,
)

/** The name of animation [id] (#33). */
internal fun animationName(id: String?): Int = when (id) {
    "fade" -> R.string.editor_animation_fade
    "zoom_in" -> R.string.editor_animation_zoom_in
    "slide_up" -> R.string.editor_animation_slide_up
    "spin" -> R.string.editor_animation_spin
    "zoom_out" -> R.string.editor_animation_zoom_out
    "slide_down" -> R.string.editor_animation_slide_down
    "ken_burns" -> R.string.editor_animation_ken_burns
    "shake" -> R.string.editor_animation_shake
    "pulse" -> R.string.editor_animation_pulse
    "typewriter" -> R.string.editor_animation_typewriter
    "fade_up" -> R.string.editor_animation_fade_up
    "pop" -> R.string.editor_animation_pop
    "slide" -> R.string.editor_animation_slide
    "bounce" -> R.string.editor_animation_bounce
    "wave" -> R.string.editor_animation_wave
    "glitch" -> R.string.editor_animation_glitch
    else -> R.string.editor_animation_none
}
