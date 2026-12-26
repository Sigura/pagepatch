package com.pagepatch

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.pagepatch.recent.RecentFiles
import com.pagepatch.viewer.ViewerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** M9: the checks in AccessibilityChecks.kt on the launcher, licences, viewer, edit mode with its shortcuts and Merge & Pages at 360 and 1280 dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class AccessibilityTest {
    @get:Rule
    val rule = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.Unconfined)

    @Test
    fun theProbeCatchesAnUnlabelledSmallClickableAndAnUnlabelledFocusable() {
        rule.setContent {
            AppTheme {
                Column {
                    Box(Modifier.testTag("bad").size(10.dp).clickable {})
                    Box(Modifier.testTag("focus").size(60.dp).focusable())
                    IconButton(onClick = {}, Modifier.testTag("good")) { Icon(Icons.Default.Close, "Close") }
                    Box(Modifier.testTag("labelled").size(48.dp).semantics { contentDescription = "Open" }.clickable {})
                }
            }
        }
        val problems = accessibilityProblems(rule)
        assertEquals(problems.joinToString("\n"), 3, problems.size)
        assertTrue(problems[0], problems[0].startsWith("node") && "\"bad\"" in problems[0] && "has no label" in problems[0])
        assertTrue(problems[1], "\"bad\"" in problems[1] && "10×10 dp" in problems[1])
        assertTrue(problems[2], "\"focus\"" in problems[2] && "has no label" in problems[2])
    }

    private fun launcher(): AppState {
        val opener = FakeOpener()
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("recent-a11y", Context.MODE_PRIVATE)
        val recent = RecentFiles(prefs, { setOf("content://test/labelled") })
        recent.opened("content://test/links", "links.pdf", 1)
        recent.opened("content://test/labelled", "labelled.pdf", 2)
        val app = testApp(opener, FakeFiles(), recent, scope = scope)
        app.refreshRecent()
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.waitForIdle()
        return app
    }

    private fun launcherAndLicences(size: String) {
        launcher()
        assertAccessible(rule, "launcher $size")
        rule.onNodeWithTag("launcher-more").performClick()
        rule.onNodeWithTag("licences").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("licence:Arimo").fetchSemanticsNodes().isNotEmpty() }
        assertAccessible(rule, "licences $size")
        rule.onNodeWithTag("licence:Arimo").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("licence-text").fetchSemanticsNodes().isNotEmpty() }
        assertAccessible(rule, "licence text $size")
    }

    private fun viewer(size: String) {
        val v = ViewerState(FakeOpener().open("merged-300"), scope, Dispatchers.Unconfined, Dispatchers.Unconfined)
        rule.setContent { AppTheme { com.pagepatch.viewer.ViewerScreen(v, onClose = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.waitForIdle()
        assertAccessible(rule, "viewer $size")
        rule.onNodeWithTag("viewer-more").performClick()
        rule.waitForIdle()
        assertAccessible(rule, "viewer menu $size")
    }

    private fun editMode(size: String) {
        val uri = "content://test/latin-standard14"
        val files = FakeFiles()
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-a11y-edit", Context.MODE_PRIVATE), { setOf(uri) })
        val app = testApp(FakeOpener(bars = false), files, recent, scope = scope)
        app.open(Source(uri, "latin-standard14.pdf", writable = true))
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("edit").performClick()
        rule.waitUntil(5_000) { app.pages != null }
        rule.waitForIdle()
        assertAccessible(rule, "edit mode $size")

        val viewer = (app.screen as Screen.Viewer).state
        val b = app.pages!![0].textBoxes.first { it.id == "b-p0-page0-o16" }.bbox
        val p = viewer.toViewport(0, (b.x0 + b.x1) / 2, (b.y0 + b.y1) / 2)
        rule.onNodeWithTag("pages").performTouchInput { click(Offset(p[0].toFloat(), p[1].toFloat())) }
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
        assertAccessible(rule, "edit mode with a selection $size")
        rule.onNodeWithTag("tool-inspector").performScrollTo().performClick()
        rule.waitForIdle()
        assertAccessible(rule, "edit mode inspector $size")
        rule.onNodeWithTag("edit-more").performClick()
        rule.onNodeWithTag("edit-shortcuts").performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithTag("shortcuts").fetchSemanticsNodes().isNotEmpty() }
        assertAccessible(rule, "shortcuts $size")
    }

    private fun merge(size: String) {
        val names = listOf("latin-standard14", "table", "labelled")
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-a11y-merge", Context.MODE_PRIVATE), { emptySet() })
        val app = testApp(FakeOpener(), FakeFiles(), recent, scope = scope)
        app.openMerge(names.map { Source("content://test/$it", "$it.pdf") }, 0)
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.waitUntil(5_000) { (app.screen as? Screen.Merge)?.state?.let { !it.busy && it.sources.size == names.size } == true }
        rule.waitForIdle()
        assertAccessible(rule, "merge $size")
    }

    @Test
    fun launcherAndLicencesCompact() = launcherAndLicences("360×800")

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun launcherAndLicencesExpanded() = launcherAndLicences("1280×800")

    @Test
    fun viewerCompact() = viewer("360×800")

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun viewerExpanded() = viewer("1280×800")

    @Test
    fun editModeCompact() = editMode("360×800")

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun editModeExpanded() = editMode("1280×800")

    @Test
    fun mergeCompact() = merge("360×800")

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun mergeExpanded() = merge("1280×800")
}
