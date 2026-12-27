package com.pagepatch.merge

import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import android.content.Context
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import com.pagepatch.App
import com.pagepatch.AppState
import com.pagepatch.AppTheme
import com.pagepatch.FakeFiles
import com.pagepatch.FakeOpener
import com.pagepatch.Fixtures
import com.pagepatch.Screen
import com.pagepatch.Source
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.recent.RecentFiles
import com.pagepatch.testApp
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
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Merge & Pages driven by touch at 360×800 dp: the three files of the golden merge, page 1 of the last one
 * deleted, saved, and the saved file's page models compared to the golden merge's.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class MergeUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val opener = FakeOpener()
    private val files = FakeFiles()
    private val exports = ArrayList<Pair<String, Boolean>>()

    private fun merging(vararg names: String): AppState {
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-merge", Context.MODE_PRIVATE), { emptySet() })
        val app = testApp(opener, files, recent, scope = CoroutineScope(Dispatchers.Unconfined), requestExport = { n, zip -> exports.add(n to zip) })
        app.openMerge(names.map { Source("content://test/$it", "$it.pdf") }, 0)
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.waitUntil(5_000) { (app.screen as? Screen.Merge)?.state?.let { !it.busy && it.sources.size == names.size } == true }
        rule.waitForIdle()
        return app
    }

    private val AppState.merge: MergeState get() = (screen as Screen.Merge).state

    private fun page(i: Int) {
        rule.onNodeWithTag("merge-grid").performScrollToIndex(i)
        rule.onNodeWithTag("merge-page-$i").performClick()
        rule.waitForIdle()
    }

    private fun export(app: AppState, uri: String): ByteArray {
        app.exportTo(uri, uri.substringAfterLast('/'))
        rule.waitUntil(10_000) { !app.merge.busy }
        assertEquals(emptyList<String>(), app.merge.errors.map { it.let { t -> kotlinx.coroutines.runBlocking { t.load() } } })
        return files.content.getValue(uri)
    }

    private fun capture(name: String) = rule.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")

    private fun modelsJson(bytes: ByteArray) = Json.Arr(analyzeDocument(loadPdf(bytes).doc).map { it.model.toJson() }).stringify()

    @Test fun deletingAPageAndSavingGivesTheGoldenMerge() {
        val app = merging("latin-standard14", "table", "labelled")
        val m = app.merge
        val first = m.pages.indexOfFirst { it.file == 2 }
        // The golden merge takes pages 2-3 of labelled.pdf: 1 and 4 go.
        val labelled = m.pages.filter { it.file == 2 }
        assertEquals(listOf(0, 1, 2, 3), labelled.map { it.pageIndex })
        capture("merge-360x800")
        rule.onNodeWithTag("merge-grid").performScrollToIndex(first)
        rule.onNodeWithTag("merge-page-$first").performTouchInput { longClick() }
        page(first + 3)
        assertEquals(listOf(labelled.first(), labelled.last()).map { it.key }, m.selected)
        capture("merge-selected-360x800")
        rule.onNodeWithTag("page-delete").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("merge-save").performClick()
        assertEquals(listOf("latin-standard14-merged.pdf" to false), exports)
        val bytes = export(app, "content://test/out/merged.pdf")
        val golden = Json.parse(File(Fixtures.root, "golden/merges/merge-three.json").readText())
        assertEquals(golden.obj.getValue("pages").stringify(), modelsJson(bytes))
        rule.waitForIdle()
        rule.onNodeWithTag("merge-exported").assertExists()
    }

    @Test fun aLongPressDragsAPageOntoAnotherTile() {
        val app = merging("latin-standard14", "table", "labelled")
        val m = app.merge
        val keys = m.pages.map { it.key }
        // Two columns at 360 dp: tile 2 is right below tile 0, a tile and the 12 dp spacing down.
        val gap = with(rule.density) { 12.dp.toPx() }
        val h = rule.onNodeWithTag("merge-page-0").fetchSemanticsNode().size.height + gap
        rule.onNodeWithTag("merge-page-0").performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithTag("merge-page-0").performTouchInput {
            repeat(10) { moveBy(Offset(0f, h / 10)) }
            up()
        }
        rule.waitForIdle()
        assertEquals(listOf(keys[1], keys[2], keys[0]) + keys.drop(3), m.pages.map { it.key })
    }

    @Test fun holdingADragAtTheBottomEdgeScrollsTheGrid() {
        val app = merging("merged-300")
        val m = app.merge
        val keys = m.pages.map { it.key }
        val grid = rule.onNodeWithTag("merge-grid").fetchSemanticsNode().boundsInRoot
        val tile = rule.onNodeWithTag("merge-page-0").fetchSemanticsNode().boundsInRoot
        // Two columns at 360 dp.
        val shown = 2 * (grid.height / tile.height).toInt()
        // The list keeps scrolling while the finger stays at the edge, so the clock is driven by hand.
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("merge-page-0").performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithTag("merge-page-0").performTouchInput {
            val dy = grid.bottom - 4 - tile.center.y
            repeat(10) { moveBy(Offset(0f, dy / 10)) }
        }
        // Two seconds held at the edge, letting each frame's scroll run.
        repeat(120) { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }
        rule.onNodeWithTag("merge-grid").performTouchInput { up() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        val order = m.pages.map { it.key }
        assertTrue("tile 0 landed at ${order.indexOf(keys[0])}, $shown tiles fit", order.indexOf(keys[0]) > 2 * shown)
        assertEquals(keys.drop(1), order - keys[0])
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun aMouseDragsATileWithoutALongPress() {
        val app = merging("latin-standard14", "table", "labelled")
        val m = app.merge
        val keys = m.pages.map { it.key }
        val gap = with(rule.density) { 12.dp.toPx() }
        val h = rule.onNodeWithTag("merge-page-0").fetchSemanticsNode().size.height + gap
        rule.onNodeWithTag("merge-page-0").performMouseInput {
            moveTo(center)
            press()
            repeat(10) { moveBy(Offset(0f, h / 10)) }
            release()
        }
        rule.waitForIdle()
        assertEquals(listOf(keys[1], keys[2], keys[0]) + keys.drop(3), m.pages.map { it.key })
        // A drag is not a click: nothing was selected.
        assertEquals(emptyList<String>(), m.selected)
    }

    @Test fun rotateDuplicateBlankAndMoveByTouchThenUndo() {
        val app = merging("latin-standard14", "table")
        val m = app.merge
        val keys = m.pages.map { it.key }
        page(0)
        rule.onNodeWithTag("page-rotate").performClick()
        rule.onNodeWithTag("page-duplicate").performClick()
        rule.onNodeWithTag("page-later").performClick()
        rule.onNodeWithTag("page-blank").performClick()
        rule.waitForIdle()
        // The page moved one place later: past its own copy, which the move keeps in front of it.
        assertEquals(listOf(90, 90), m.pages.filter { it.file == 0 && it.pageIndex == 0 }.map { it.rotate })
        assertEquals(keys.size + 2, m.pages.size)
        assertTrue(m.pages.any { it.blank })
        capture("merge-edited-360x800")
        repeat(4) { rule.onNodeWithTag("merge-undo").performClick() }
        rule.waitForIdle()
        assertEquals(keys, m.pages.map { it.key })
        assertEquals(listOf(0), m.pages.filter { it.file == 0 && it.pageIndex == 0 }.map { it.rotate })
    }

    @Test fun aLongPressStartsATouchSelectionThatTapsExtend() {
        val app = merging("latin-standard14", "table")
        val m = app.merge
        rule.onNodeWithTag("merge-page-0").performTouchInput { longClick() }
        page(1)
        assertEquals(m.pages.take(2).map { it.key }, m.selected)
        rule.onNodeWithTag("merge-clear").performClick()
        assertEquals(emptyList<String>(), m.selected)
    }

    @Test fun eachFileAndEveryNPagesExportAsZips() {
        val app = merging("latin-standard14", "table")
        val m = app.merge
        rule.onNodeWithTag("merge-menu").performClick()
        rule.onNodeWithTag("export-files").performClick()
        val zip = export(app, "content://test/out/files.zip")
        assertEquals(listOf("latin-standard14-files.zip" to true), exports)
        assertEquals(listOf("latin-standard14.pdf", "table.pdf"), entries(zip).map { it.first })
        assertEquals(listOf(m.pages.count { it.file == 0 }, m.pages.count { it.file == 1 }), entries(zip).map { loadPdf(it.second).doc.pageCount() })

        rule.onNodeWithTag("merge-menu").performClick()
        rule.onNodeWithTag("export-split").performClick()
        rule.onNodeWithTag("split-every").performTextReplacement("2")
        rule.onNodeWithTag("split-go").performClick()
        val split = entries(export(app, "content://test/out/split.zip"))
        val n = m.pages.size
        assertEquals((1..(n + 1) / 2).map { "latin-standard14-part$it.pdf" }, split.map { it.first })
        assertEquals(List(n / 2) { 2 } + List(n % 2) { 1 }, split.map { loadPdf(it.second).doc.pageCount() })
    }

    private fun entries(zip: ByteArray): List<Pair<String, ByteArray>> = ZipInputStream(zip.inputStream()).use { z ->
        generateSequence { z.nextEntry }.map { it.name to z.readBytes() }.toList()
    }
}
