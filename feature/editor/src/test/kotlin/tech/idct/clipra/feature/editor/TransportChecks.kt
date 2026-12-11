package tech.idct.clipra.feature.editor

import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp

/**
 * What is wrong with the editor's transport (#354), one line each: a control of [fullSize]
 * narrower than its size, no timecode, a control or text outside the node tagged [within] or
 * over another, or a text of the transport cut or on more than one line.
 */
internal fun SemanticsNodeInteractionsProvider.transportProblems(
    within: String,
    fullSize: Map<String, Dp>,
): List<String> {
    val problems = mutableListOf<String>()
    fullSize.forEach { (tag, size) ->
        runCatching { onNodeWithTag(tag).assertWidthIsAtLeast(size) }
            .onFailure { problems += "$tag narrower than $size" }
    }
    if (onAllNodesWithTag("timecode").fetchSemanticsNodes().isEmpty()) problems += "no timecode"
    val area = onNodeWithTag(within).getUnclippedBoundsInRoot()
    val shown = (listOf("timecode", "duration", "fit") + fullSize.keys).mapNotNull { tag ->
        onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()?.let {
            tag to onNodeWithTag(tag).getUnclippedBoundsInRoot()
        }
    }
    shown.forEachIndexed { index, (tag, box) ->
        if (box.left < area.left - SLACK || box.right > area.right + SLACK) {
            problems += "$tag outside $within"
        }
        shown.drop(index + 1).filter { (_, other) -> box.overlaps(other) }
            .forEach { (otherTag, _) -> problems += "$tag over $otherTag" }
    }
    val cut = textsCut(within = "transport", oneLine = true)
    return problems + cut.map { "\"$it\" cut" }
}

private fun DpRect.overlaps(other: DpRect) =
    minOf(right, other.right) - maxOf(left, other.left) > SLACK &&
        minOf(bottom, other.bottom) - maxOf(top, other.top) > SLACK

/** Rounding between px and dp. */
private val SLACK = 0.5.dp
