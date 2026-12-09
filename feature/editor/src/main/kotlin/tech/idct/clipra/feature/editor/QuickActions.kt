package tech.idct.clipra.feature.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import tech.idct.clipra.core.designsystem.component.IconAction
import tech.idct.clipra.core.designsystem.icon.ClipraIcons
import tech.idct.clipra.core.designsystem.theme.ClipraDimens
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.edit.canSplitAt

/**
 * The quick actions on the selected clip (#293), a row between the timeline and the clip tools:
 * Layer order on the left, Previous frame, Cut left, Split, Cut right, Next frame in the middle,
 * Delete on the right. The cuts are off unless the playhead is inside the clip far enough to
 * split it there, by the rule Split itself follows ([canSplitAt]). A locked layer is not an off
 * state: the edit is refused and the editor says why. Previous frame and Next frame are always
 * on: at either end of the project, a tap leaves the playhead where it is (#342).
 */
@Composable
internal fun QuickActions(
    project: Project,
    clipId: String,
    playheadUs: Long,
    callbacks: EditorCallbacks,
    modifier: Modifier = Modifier,
) {
    val (layer, clip) = project.findClip(clipId) ?: return
    val canCut = clip.canSplitAt(playheadUs)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(ClipraDimens.TouchTarget)
            .padding(horizontal = 4.dp)
            .testTag("quick-actions"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LayerOrder(project, layer.id, callbacks.onMoveLayer)
        Spacer(Modifier.weight(1f))
        IconAction(
            icon = ClipraIcons.SkipBack,
            contentDescription = stringResource(R.string.editor_previous_frame),
            onClick = { callbacks.onStepFrame(false) },
            modifier = Modifier.testTag("previous-frame"),
        )
        IconAction(
            icon = ClipraIcons.CutLeft,
            contentDescription = stringResource(R.string.editor_quick_cut_left),
            onClick = callbacks.onCutLeft,
            enabled = canCut,
            modifier = Modifier.testTag("quick-cut-left"),
        )
        IconAction(
            icon = ClipraIcons.Split,
            contentDescription = stringResource(R.string.editor_tool_split),
            onClick = callbacks.onSplit,
            enabled = canCut,
            modifier = Modifier.testTag("quick-split"),
        )
        IconAction(
            icon = ClipraIcons.CutRight,
            contentDescription = stringResource(R.string.editor_quick_cut_right),
            onClick = callbacks.onCutRight,
            enabled = canCut,
            modifier = Modifier.testTag("quick-cut-right"),
        )
        IconAction(
            icon = ClipraIcons.SkipForward,
            contentDescription = stringResource(R.string.editor_next_frame),
            onClick = { callbacks.onStepFrame(true) },
            modifier = Modifier.testTag("next-frame"),
        )
        Spacer(Modifier.weight(1f))
        IconAction(
            icon = ClipraIcons.Delete,
            contentDescription = stringResource(R.string.editor_tool_delete),
            onClick = callbacks.onDelete,
            modifier = Modifier.testTag("quick-delete"),
        )
    }
}

/**
 * Layer order: a menu that moves the selected clip's layer, with its other clips, one place up
 * or down. Off while the project has one layer.
 */
@Composable
private fun LayerOrder(
    project: Project,
    layerId: String,
    onMove: (layerId: String, toIndex: Int) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val index = project.layerIndexOf(layerId)
    Box {
        IconAction(
            icon = ClipraIcons.Layers,
            contentDescription = stringResource(R.string.editor_quick_layer_order),
            onClick = { open = true },
            enabled = project.layers.size > 1,
            modifier = Modifier.testTag("quick-layer-order"),
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.editor_layer_up)) },
                onClick = {
                    open = false
                    onMove(layerId, index + 1)
                },
                enabled = index < project.layers.lastIndex,
                modifier = Modifier.testTag("quick-layer-up"),
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.editor_layer_down)) },
                onClick = {
                    open = false
                    onMove(layerId, index - 1)
                },
                enabled = index > 0,
                modifier = Modifier.testTag("quick-layer-down"),
            )
        }
    }
}
