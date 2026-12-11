package tech.idct.clipra.feature.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import tech.idct.clipra.core.designsystem.ClipraTheme
import tech.idct.clipra.feature.editor.timeline.formatTimecode

/** How the transport shows the playhead's time and the project's duration (#354). */
internal enum class TimeForm {
    /** "00:07.12 / 00:42.00" on one line. */
    Inline,

    /** The duration on a line of its own under the timecode. */
    Stacked,

    /** Only the playhead's time. */
    TimeOnly,

    /** Nothing: not even the timecode fits on one line. */
    None,
}

/**
 * The form that fits [maxWidth] × [maxHeight] px, given the one-line sizes of the timecode
 * ([time]) and of the duration ([total]) and the [gap] between them side by side. Each text is
 * shown whole on one line or not at all, never broken or cut.
 */
internal fun timeForm(time: IntSize, total: IntSize, gap: Int, maxWidth: Int, maxHeight: Int) =
    when {
        time.width > maxWidth || time.height > maxHeight -> TimeForm.None

        time.width + gap + total.width <= maxWidth &&
            maxOf(time.height, total.height) <= maxHeight -> TimeForm.Inline

        maxOf(time.width, total.width) <= maxWidth &&
            time.height + total.height <= maxHeight -> TimeForm.Stacked

        else -> TimeForm.TimeOnly
    }

/** The transport's texts: the meta face at the chip's size. */
@Composable
internal fun transportTextStyle(): TextStyle {
    val type = ClipraTheme.typography
    return type.meta.copy(fontSize = type.chip.fontSize)
}

/**
 * The transport's time, "00:07.12 / 00:42.00", in the room the transport leaves it (#354): side
 * by side when both fit, else the duration under the timecode, else (two lines taller than the
 * row, as with a large font) only the playhead's time. Neither text is ever broken.
 */
@Composable
internal fun TransportTime(playheadUs: Long, durationUs: Long, modifier: Modifier = Modifier) {
    val colors = ClipraTheme.colors
    val style = transportTextStyle()
    val time = formatTimecode(playheadUs)
    val total = "/ " + formatTimecode(durationUs)
    BoxWithConstraints(modifier = modifier, contentAlignment = Alignment.CenterStart) {
        val measurer = rememberTextMeasurer()
        val gap = with(LocalDensity.current) { TIME_GAP.dp.roundToPx() }
        val form = timeForm(
            time = measurer.measure(time, style, softWrap = false, maxLines = 1).size,
            total = measurer.measure(total, style, softWrap = false, maxLines = 1).size,
            gap = gap,
            maxWidth = constraints.maxWidth,
            maxHeight = constraints.maxHeight,
        )
        when (form) {
            TimeForm.Inline -> Row(horizontalArrangement = Arrangement.spacedBy(TIME_GAP.dp)) {
                OneLine(time, style, colors.textPrimary, "timecode")
                OneLine(total, style, colors.textTertiary, "duration")
            }

            TimeForm.Stacked -> Column {
                OneLine(time, style, colors.textPrimary, "timecode")
                OneLine(total, style, colors.textTertiary, "duration")
            }

            TimeForm.TimeOnly -> OneLine(time, style, colors.textPrimary, "timecode")

            TimeForm.None -> Unit
        }
    }
}

@Composable
private fun OneLine(text: String, style: TextStyle, color: Color, tag: String) {
    Text(
        text = text,
        style = style,
        color = color,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier.testTag(tag),
    )
}

/** Between the timecode and the duration side by side, in dp. */
private const val TIME_GAP = 6
