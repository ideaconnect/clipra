package tech.idct.clipra.feature.editor

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertEquals

/**
 * Fails when a text on the screen is cut: shortened with an ellipsis, clipped at its end, or a
 * word broken over two lines, as "Udostępni" / "j" on a 360 dp phone (#237). Texts in
 * [mayBreak], such as file names, may break anywhere, but not be cut. With [within], only the
 * texts inside the node with that test tag are checked; with [oneLine], each of them must also
 * stay on one line and whole in height, as the transport's (#354): "00:07.1" / "2" breaks no
 * word, but it is broken.
 */
internal fun SemanticsNodeInteractionsProvider.assertNoTextCut(
    vararg mayBreak: String,
    within: String? = null,
    oneLine: Boolean = false,
) {
    val cut = textsCut(*mayBreak, within = within, oneLine = oneLine)
    assertEquals("Texts that don't fit", emptyList<String>(), cut)
}

/** The texts [assertNoTextCut] fails on. */
internal fun SemanticsNodeInteractionsProvider.textsCut(
    vararg mayBreak: String,
    within: String? = null,
    oneLine: Boolean = false,
): List<String> {
    val hasText = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
    return onAllNodes(
        if (within == null) hasText else hasText and hasAnyAncestor(hasTestTag(within)),
        useUnmergedTree = true,
    ).fetchSemanticsNodes().flatMap { node ->
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        layouts
    }.filter {
        it.isCut(it.layoutInput.text.text in mayBreak) ||
            (oneLine && (it.lineCount > 1 || it.didOverflowHeight))
    }.map { it.layoutInput.text.text }
}

private fun TextLayoutResult.isCut(mayBreak: Boolean): Boolean {
    val text = layoutInput.text.text
    val brokenWord = !mayBreak && (0 until lineCount - 1).any { line ->
        val end = getLineEnd(line)
        end in 1 until text.length && text[end - 1].isLetter() && text[end].isLetter()
    }
    // A line wider than the text's box is clipped at its end (one line, no soft wrap).
    val clipped = (0 until lineCount).any { getLineRight(it) - getLineLeft(it) > size.width + 1 }
    return clipped || multiParagraph.didExceedMaxLines || brokenWord ||
        (0 until lineCount).any { isLineEllipsized(it) }
}
