package com.pagepatch.editor

import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.ExperimentalTestApi
import android.content.Context
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import com.github.takahirom.roborazzi.captureRoboImage
import com.pagepatch.App
import com.pagepatch.AppState
import com.pagepatch.AppTheme
import com.pagepatch.FakeFiles
import com.pagepatch.FakeOpener
import com.pagepatch.Fixtures
import com.pagepatch.FlowPrompt
import com.pagepatch.Screen
import com.pagepatch.Source
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.applyEdits
import com.pagepatch.core.edit.savedBytes
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.recent.RecentFiles
import com.pagepatch.testApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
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

/**
 * The editor's page list and the page flow's questions, by touch at 360×800 dp: the arrangement the golden
 * arrange-pages case makes, saved through the arrangement; and a table pushed past the last page.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class PagesUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val opener = FakeOpener()
    private val files = FakeFiles()

    private fun editing(fixture: String): AppState {
        val uri = "content://test/$fixture"
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-pages", Context.MODE_PRIVATE), { setOf(uri) })
        val app = testApp(opener, files, recent, scope = CoroutineScope(Dispatchers.Unconfined))
        app.open(Source(uri, "$fixture.pdf", writable = true))
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("edit").performClick()
        rule.waitUntil(5_000) { app.pages != null }
        rule.waitForIdle()
        return app
    }

    private fun tap(tag: String, app: AppState) {
        rule.onNodeWithTag("page-list").performScrollToNode(hasTestTag(tag))
        // The tools scroll sideways at 360 dp.
        rule.onNodeWithTag(tag).performScrollTo().performClick()
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
    }

    @Test fun thePageListMakesTheGoldenArrangementAndSaveAppliesIt() {
        val app = editing("labelled")
        rule.onNodeWithTag("tool-pages").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/outputs/roborazzi/edit-pages-360x800.png")
        tap("page-rotate:0", app)
        tap("page-delete:1", app)
        tap("page-up:3", app)
        tap("page-up:3", app)
        val golden = Json.parse(File(Fixtures.root, "golden/edits/arrange-pages.json").readText()).obj
        val goldenOps = golden.getValue("ops").arr
        assertEquals(goldenOps.last().stringify(), app.ops.last().stringify())
        assertEquals(listOf("Rotate page 1 to 90°", "Delete page 2", "Move page 2 to position 3", "Move page 1 to position 2"), app.ops.mapIndexed { i, op -> com.pagepatch.core.edit.describeOp(op, "", app.ops.subList(0, i), 4) })

        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        val edited = File(Fixtures.root, "golden/edits/arrange-pages.pdf").readBytes()
        val noFonts = object : com.pagepatch.core.fonts.FontSource {
            override fun list() = emptyList<com.pagepatch.core.fonts.FontFace>()
            override fun bytes(face: com.pagepatch.core.fonts.FontFace) = error("no fonts")
        }
        val goldenPages = applyEdits(Fixtures.bytes("labelled"), goldenOps.map { EditOp.parse(it) }, noFonts).pages
        assertArrayEquals(savedBytes(edited, goldenOps, goldenPages), files.content.getValue("content://test/labelled"))
        rule.waitUntil(5_000) { app.pages != null }
        assertEquals(3, app.pages!!.size)
    }

    @Test fun theEditViewShowsThePagesInDisplayOrder() {
        val app = editing("labelled")
        val v = (app.screen as Screen.Viewer).state
        val arrange = Json.parse(File(Fixtures.root, "golden/edits/arrange-pages.json").readText()).obj.getValue("ops").arr.last()
        app.edit(listOf(arrange))
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
        assertEquals(listOf(3, 0, 2), (0 until v.layout.shownCount).map { v.layout.pageAt(it) })
        // The page that was shown stays on screen, now second.
        assertEquals(0, v.currentPage)
        // Numbers count the display order; the file's labels name the original pages, so they are not used.
        assertEquals("2 / 3", v.indicator)
        assertTrue(v.goTo("1"))
        assertEquals(3, v.currentPage)
        assertEquals("1 / 3", v.indicator)
        v.goToPosition(v.layout.shownCount - 1)
        assertEquals(v.layout.scrollFor(2), v.scrollY, 0.0)
        assertTrue(v.scrollY > 0.0)
        assertTrue(1 !in v.layout.visiblePages(0.0, extra = 3))

        app.undo()
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
        assertEquals(null, v.displayOrder)
        assertEquals(listOf("i", "ii", "A-1", "A-2")[v.currentPage], v.indicator)
    }

    @Test fun aLongPressDragsAPageToAnotherPlace() {
        val app = editing("labelled")
        rule.onNodeWithTag("tool-pages").performScrollTo().performClick()
        rule.waitForIdle()
        val h = rule.onNodeWithTag("page-row:0").fetchSemanticsNode().size.height.toFloat()
        rule.onNodeWithTag("page-row:0").performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithTag("page-row:0").performTouchInput {
            repeat(10) { moveBy(Offset(0f, 2 * h / 10)) }
            up()
        }
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
        assertEquals("""{"type":"arrangePages","order":[{"page":1},{"page":2},{"page":0},{"page":3}],"blanks":[]}""", app.ops.single().stringify())
        assertEquals(listOf(1, 2, 0, 3), (app.screen as Screen.Viewer).state.displayOrder)
    }

    @Test fun holdingADragAtTheBottomEdgeScrollsTheList() {
        val app = editing("merged-300")
        rule.onNodeWithTag("tool-pages").performScrollTo().performClick()
        rule.waitForIdle()
        val list = rule.onNodeWithTag("page-list").fetchSemanticsNode().boundsInRoot
        val row = rule.onNodeWithTag("page-row:0").fetchSemanticsNode().boundsInRoot
        val shown = (list.height / row.height).toInt()
        // The list keeps scrolling while the finger stays at the edge, so the clock is driven by hand.
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("page-row:0").performTouchInput { down(center) }
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithTag("page-row:0").performTouchInput {
            val dy = list.bottom - 4 - row.center.y
            repeat(10) { moveBy(Offset(0f, dy / 10)) }
        }
        // Two seconds held at the edge, letting each frame's scroll run.
        repeat(120) { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }
        rule.onNodeWithTag("page-list").performTouchInput { up() }
        rule.mainClock.autoAdvance = true
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
        val order = (app.screen as Screen.Viewer).state.displayOrder!!
        assertTrue("page 0 landed at ${order.indexOf(0)}, $shown rows fit", order.indexOf(0) > 2 * shown)
        assertEquals((1 until app.pages!!.size).toList(), order - 0)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun aMouseDragsAPageWithoutALongPress() {
        val app = editing("labelled")
        rule.onNodeWithTag("tool-pages").performScrollTo().performClick()
        rule.waitForIdle()
        val h = rule.onNodeWithTag("page-row:0").fetchSemanticsNode().size.height.toFloat()
        rule.onNodeWithTag("page-row:0").performMouseInput {
            moveTo(center)
            press()
            repeat(10) { moveBy(Offset(0f, 2 * h / 10)) }
            release()
        }
        rule.waitUntil(5_000) { !app.busy }
        rule.waitForIdle()
        assertEquals("""{"type":"arrangePages","order":[{"page":1},{"page":2},{"page":0},{"page":3}],"blanks":[]}""", app.ops.single().stringify())
        assertEquals(listOf(1, 2, 0, 3), (app.screen as Screen.Viewer).state.displayOrder)
    }

    @Test fun contentPushedPastTheLastPageAsksAndCopyAddsAPage() {
        val app = editing("paged-table")
        val t = app.pages!![0].tables[0]
        app.edit(List(30) { Json.parse("""{"type":"tableInsertRow","tableId":"${t.id}","index":3,"position":"below"}""") })
        rule.waitUntil(10_000) { !app.busy }
        rule.waitForIdle()
        val p = app.prompt as FlowPrompt.NewPage
        assertEquals("Page 2", p.pageNumber)
        rule.onRoot().captureRoboImage("build/outputs/roborazzi/edit-flow-prompt-360x800.png")
        rule.onNodeWithTag("prompt-copy").performClick()
        rule.waitUntil(10_000) { !app.busy }
        rule.waitForIdle()
        assertEquals("""{"type":"setPageFlow","newPages":"copy","pageNumbers":"omit"}""", app.ops[30].stringify())
        assertEquals(3, app.pages!!.size)
        assertTrue(app.pages!![2].added == true)
        // The cut table was asked about with the new page: its header rows repeat.
        assertEquals("""{"type":"tableContinuation","tableId":"${t.id}","repeatHeader":true}""", app.ops.last().stringify())
        assertTrue(app.prompt == null)
    }

    @Test fun cancelTakesBackTheChangeThatPushedContentPastTheLastPage() {
        val app = editing("paged-table")
        val t = app.pages!![0].tables[0]
        app.edit(listOf(Json.parse("""{"type":"setCellText","tableId":"${t.id}","row":2,"col":0,"text":"x"}""")))
        rule.waitUntil(10_000) { !app.busy }
        app.edit(List(30) { Json.parse("""{"type":"tableInsertRow","tableId":"${t.id}","index":3,"position":"below"}""") })
        rule.waitUntil(10_000) { !app.busy }
        rule.waitForIdle()
        rule.onNodeWithTag("prompt-cancel").performClick()
        rule.waitUntil(10_000) { !app.busy }
        rule.waitForIdle()
        assertEquals(1, app.ops.size)
        assertEquals(2, app.pages!!.size)
        assertEquals(2, analyzeDocument(loadPdf(Fixtures.bytes("paged-table")).doc).size)
    }
}
