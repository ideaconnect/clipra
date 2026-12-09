package tech.idct.clipra.feature.export

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import tech.idct.clipra.core.designsystem.ClipraTheme
import tech.idct.clipra.core.designsystem.component.SwitchRow
import tech.idct.clipra.core.model.export.ExportSettings
import kotlin.math.roundToInt

/**
 * Custom bitrate (#333): a switch under Quality and, while it is on, the video bitrate typed in
 * Mbps. It stays the same at every resolution, frame rate and codec, as on the desktop, and is
 * saved as [ExportSettings.customMbps].
 */
@Composable
internal fun CustomBitrate(settings: ExportSettings, onChange: (ExportSettings) -> Unit) {
    val custom = settings.customMbps
    SwitchRow(
        title = stringResource(R.string.export_custom_bitrate),
        checked = custom != null,
        onCheckedChange = { onChange(settings.withCustomBitrate(it)) },
        modifier = Modifier.fillMaxWidth().testTag("custom-bitrate"),
    )
    if (custom != null) {
        BitrateField(
            mbps = ExportSettings.custom(custom),
            onValue = { onChange(settings.copy(customMbps = ExportSettings.custom(it))) },
        )
    }
}

/**
 * Turned on, a custom bitrate starts from the number on the rate line (one decimal, as the
 * desktop rounds it); turned off, the preset under it is back.
 */
internal fun ExportSettings.withCustomBitrate(on: Boolean): ExportSettings = when {
    !on -> copy(customMbps = null)
    customMbps != null -> this
    else -> copy(customMbps = ExportSettings.custom((videoMbps * 10).roundToInt() / 10.0))
}

/** A typed bitrate, with a comma or a dot; null when it is not a finite number. */
internal fun parseMbps(text: String): Double? =
    text.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() }

/**
 * "Bitrate 12.0 Mbps", one decimal in the user's number format, as the rate line shows it.
 * A value is applied as it is typed, so a preset tap, the switch or Export to Gallery right
 * after it, without Done, already sees it. A text that is not a number changes nothing. The
 * typed text stays while the field has the focus; once Done or a tap elsewhere takes the focus,
 * the field shows the applied value again.
 */
@Composable
private fun BitrateField(mbps: Double, onValue: (Double) -> Unit) {
    val colors = ClipraTheme.colors
    val type = ClipraTheme.typography
    val focus = LocalFocusManager.current
    val label = stringResource(R.string.export_bitrate)
    val shown = "%.1f".format(mbps)
    var text by remember { mutableStateOf(shown) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(shown, focused) { if (!focused) text = shown }
    val valueStyle = type.meta.copy(
        fontSize = type.body.fontSize,
        color = colors.textPrimary,
        textAlign = TextAlign.End,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(ClipraTheme.shapes.button)
            .background(colors.surface)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(text = label, style = type.caption, color = colors.textSecondary)
        BasicTextField(
            value = text,
            onValueChange = {
                text = it
                // Applied at once: the tap that ends Custom also removes the field, and a tap on
                // another control keeps its focus, so an apply on focus loss would come too late.
                parseMbps(it)?.let(onValue)
            },
            singleLine = true,
            textStyle = valueStyle,
            cursorBrush = SolidColor(colors.accent),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Decimal,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            modifier = Modifier
                .weight(1f)
                .semantics { contentDescription = label }
                .testTag("custom-mbps")
                .onFocusChanged { state -> focused = state.isFocused },
        )
        Text(
            text = stringResource(R.string.export_mbps),
            style = valueStyle.copy(color = colors.textSecondary),
        )
    }
}
