package com.pagepatch

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.isRoot
import org.junit.Assert.fail

/**
 * M9's accessibility checks on the merged semantics tree, in place of ATF, which doesn't see Compose nodes under
 * Robolectric: every clickable or focusable node has a label and a touch target of at least 48 dp each way.
 */
const val MIN_TOUCH_DP = 48f

fun accessibilityProblems(rule: ComposeTestRule): List<String> {
    val density = rule.density.density
    val problems = mutableListOf<String>()
    fun visit(node: SemanticsNode) {
        val c = node.config
        val hidden = SemanticsProperties.HideFromAccessibility in c || SemanticsProperties.InvisibleToUser in c
        val actionable = SemanticsActions.OnClick in c || SemanticsActions.OnLongClick in c || SemanticsProperties.Focused in c
        if (actionable && !hidden) {
            val what = describe(node)
            val label = c.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                c.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                listOfNotNull(c.getOrNull(SemanticsProperties.EditableText)?.text)
            if (label.none { it.isNotBlank() }) problems.add("$what has no label")
            // The size of the node's layout, which includes the space Material reserves around a 40 dp icon button
            // (minimumInteractiveComponentSize) and isn't clipped by a scroll container. The touch bounds would also
            // count Compose's hit-test slop, which any clickable gets and a neighbouring target takes over.
            val w = maxOf(node.size.width, node.layoutInfo.width) / density
            val h = maxOf(node.size.height, node.layoutInfo.height) / density
            if (w < MIN_TOUCH_DP - 0.5f || h < MIN_TOUCH_DP - 0.5f) problems.add("$what is %.0f×%.0f dp, under %.0f dp".format(w, h, MIN_TOUCH_DP))
        }
        node.children.forEach(::visit)
    }
    // A menu or a dialog is a root of its own, beside the screen's.
    rule.onAllNodes(isRoot()).fetchSemanticsNodes().forEach(::visit)
    return problems
}

private fun describe(node: SemanticsNode): String {
    val c = node.config
    val name = c.getOrNull(SemanticsProperties.TestTag)
        ?: c.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
        ?: c.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
    return "node ${node.id}" + (name?.let { " \"$it\"" } ?: "") + " at ${node.boundsInRoot}"
}

fun assertAccessible(rule: ComposeTestRule, screen: String) {
    val problems = accessibilityProblems(rule)
    if (problems.isNotEmpty()) fail("$screen: ${problems.size} accessibility problem(s):\n" + problems.joinToString("\n"))
}
