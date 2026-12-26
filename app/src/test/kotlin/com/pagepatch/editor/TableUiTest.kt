package com.pagepatch.editor

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.ExperimentalTestApi
import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import com.pagepatch.recent.RecentFiles
import com.pagepatch.testApp
import com.pagepatch.viewer.ViewerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The M6 gate for the Table tool: the cell toolbar and the cell editor driven by touch at 360×800 dp on table.pdf,
 * saved and compared to the golden edit the same ops make, and the setup (Step 1, then the mesh) at 1280×800 dp.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class TableUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val opener = FakeOpener(bars = false)
    private val files = FakeFiles()
    private val uri = "content://test/table"

    private fun editing(): AppState {
        files.writable.add(uri)
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-table", Context.MODE_PRIVATE), { setOf(uri) })
        val app = testApp(opener, files, recent, scope = CoroutineScope(Dispatchers.Unconfined))
        app.open(Source(uri, "table.pdf", writable = true))
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("edit").performClick()
        rule.waitUntil(5_000) { app.pages != null }
        rule.waitForIdle()
        return app
    }

    private val AppState.viewer: ViewerState get() = (screen as Screen.Viewer).state

    private fun AppState.at(x: Double, y: Double): Offset = viewer.toViewport(0, x, y).let { Offset(it[0].toFloat(), it[1].toFloat()) }

    private fun AppState.cell(row: Int, col: Int): Offset {
        val b = pages!![0].tables[0].cells.first { it.row == row && it.col == col }.bbox
        return at((b.x0 + b.x1) / 2, (b.y0 + b.y1) / 2)
    }

    private fun tap(p: Offset) {
        rule.onNodeWithTag("pages").performTouchInput { click(p) }
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
    }

    private fun drag(from: Offset, to: Offset) {
        rule.onNodeWithTag("pages").performTouchInput {
            down(from)
            for (k in 1..10) moveTo(from + (to - from) * (k / 10f))
            up()
        }
        rule.waitForIdle()
    }

    private fun capture(name: String) = rule.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")

    private fun type(app: AppState, row: Int, col: Int, text: String) {
        tap(app.cell(row, col))
        tap(app.cell(row, col))
        rule.onNodeWithTag("cell-field").performTextReplacement(text)
        rule.onNodeWithTag("cell-done").performClick()
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
    }

    @Test
    fun theCellToolbarInsertsARowAndTheCellEditorFillsItIn() {
        val app = editing()
        val id = app.pages!![0].tables[0].id
        tap(app.cell(1, 0))
        assertEquals(1, app.editor.tables.cell?.row)
        rule.onNodeWithTag("table-toolbar").assertExists()
        capture("table-toolbar-360x800")
        rule.onNodeWithTag("row-below").performScrollTo().performClick()
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
        assertEquals(5, app.pages!![0].tables[0].rows.size)
        tap(app.cell(2, 0))
        tap(app.cell(2, 0))
        rule.onNodeWithTag("cell-field").performTextReplacement("Bananas")
        capture("table-cell-editor-360x800")
        rule.onNodeWithTag("cell-done").performClick()
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
        type(app, 1, 3, "12.50")
        val ops = app.history.ops.map { it.stringify() }
        assertEquals(
            listOf(
                """{"type":"tableInsertRow","tableId":"$id","index":1,"position":"below"}""",
                """{"type":"setCellText","tableId":"$id","row":2,"col":0,"text":"Bananas"}""",
                """{"type":"setCellText","tableId":"$id","row":1,"col":3,"text":"12.50"}""",
            ),
            ops,
        )
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        assertArrayEquals(File(Fixtures.root, "golden/edits/table-insert-row.pdf").readBytes(), files.content.getValue(uri))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun tabGoesFromTheTextBoxesIntoTheTableAndOut() {
        val app = editing()
        val boxes = app.pages!![0].textBoxes.map { it.id }
        val tab = { back: Boolean ->
            rule.onRoot().performKeyInput { if (back) withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } else pressKey(Key.Tab) }
            rule.waitForIdle()
        }
        val at = { app.editor.tables.cell?.let { "${it.tableId}:${it.row}:${it.col}" } ?: app.editor.selected }
        repeat(boxes.size) { tab(false) }
        assertEquals(boxes.last(), at())
        tab(false)
        assertEquals("t-p0-0:0:0", at())
        tab(false)
        assertEquals("t-p0-0:0:1", at())
        tab(true)
        tab(true)
        assertEquals(boxes.last(), at())
        // Shift+Tab from the first box comes into the table at its last cell; Tab after that cell wraps to the first box.
        repeat(boxes.size) { tab(true) }
        assertEquals("t-p0-0:3:3", at())
        tab(false)
        assertEquals(boxes.first(), at())
    }

    @Test
    fun draggingAColumnBorderResizesTheTable() {
        val app = editing()
        val t = app.pages!![0].tables[0]
        tap(app.cell(0, 0))
        val x = t.cols[0].x1
        val y = (t.rows[1].y0 + t.rows[1].y1) / 2
        drag(app.at(x, y), app.at(x + 40, y))
        rule.waitUntil(5_000) { !app.busy }
        val op = app.history.ops.single().obj
        assertEquals(Json.Str("resizeTable"), op["type"])
        val widths = (op["colWidths"] as Json.Arr).items.map { it.num }
        assertEquals(t.cols.size, widths.size)
        assertEquals(t.cols[0].x1 - t.cols[0].x0 + 40, widths[0], 0.6)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun theTableToolSetsUpATableFromADrawnRectangle() {
        val app = editing()
        val t = app.pages!![0].tables[0]
        rule.onNodeWithTag("tool-table").performClick()
        rule.waitForIdle()
        drag(app.at(t.bbox.x0 - 6, t.bbox.y1 + 6), app.at(t.bbox.x1 + 6, t.bbox.y0 - 6))
        rule.waitUntil(5_000) { app.editor.tables.setup != null }
        rule.waitForIdle()
        val s = app.editor.tables.setup!!
        assertEquals(t.id, s.draft.tableId)
        assertEquals(t.rows.size, s.rows)
        assertEquals(t.cols.size, s.cols)
        rule.onNodeWithTag("setup-step1").assertExists()
        capture("table-setup-step1-1280x800")
        rule.onNodeWithTag("setup-ok").performClick()
        rule.waitForIdle()
        assertNotNull(s.mesh)
        rule.onNodeWithTag("setup-toolbar").assertExists()
        capture("table-setup-mesh-1280x800")
        rule.onNodeWithTag("setup-confirm").performScrollTo().performClick()
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
        assertEquals(Json.Str("defineTable"), app.history.ops.single().obj["type"])
        assertEquals(Tool.SELECT, app.editor.tool)
        assertNotNull(app.pages!![0].tables.first { it.id == t.id }.setup)
    }
}
