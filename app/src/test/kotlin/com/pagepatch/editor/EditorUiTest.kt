package com.pagepatch.editor

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.KeyInjectionScope
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import com.github.takahirom.roborazzi.captureRoboImage
import com.pagepatch.App
import com.pagepatch.AppState
import com.pagepatch.FakeFiles
import com.pagepatch.FakeOpener
import com.pagepatch.Fixtures
import com.pagepatch.ui.res.*
import com.pagepatch.Screen
import com.pagepatch.Source
import com.pagepatch.document.Mode
import com.pagepatch.recent.RecentFiles
import com.pagepatch.testApp
import com.pagepatch.AppTheme
import com.pagepatch.viewer.ViewerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
 * The M5 gate: edit mode driven by touch at 360×800 dp on latin-standard14, saved over a file the app wrote, with the
 * saved bytes compared to the golden edit the same ops make. Pages are rendered white (no fake text bars), as the
 * margins around the boxes are on a real page, so the fill detection finds no background, as on the web.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class EditorUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val opener = FakeOpener(bars = false)
    private val files = FakeFiles()
    private val uri = "content://test/latin-standard14"

    private fun golden(name: String) = File(Fixtures.root, "golden/edits/$name.pdf").readBytes()

    private var fontRequests = 0

    private val shared = ArrayList<String>()

    private fun editing(): AppState {
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-edit", Context.MODE_PRIVATE), { setOf(uri) })
        val app = testApp(
            opener, files, recent, scope = CoroutineScope(Dispatchers.Unconfined), requestFontFile = { fontRequests++ },
            share = { _, name -> shared.add(name) }, shareDir = java.nio.file.Files.createTempDirectory("share").toFile(),
        )
        app.open(Source(uri, "latin-standard14.pdf", writable = true))
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("edit").performClick()
        rule.waitUntil(5_000) { app.pages != null }
        rule.waitForIdle()
        return app
    }

    private val AppState.viewer: ViewerState get() = (screen as Screen.Viewer).state

    /** Viewport point of a point in page 1's user space; the pages canvas fills the viewport. */
    private fun AppState.at(x: Double, y: Double): Offset = viewer.toViewport(0, x, y).let { Offset(it[0].toFloat(), it[1].toFloat()) }

    private fun AppState.centre(id: String): Offset {
        val b = pages!![0].textBoxes.first { it.id == id }.bbox
        return at((b.x0 + b.x1) / 2, (b.y0 + b.y1) / 2)
    }

    private fun tap(p: Offset) {
        rule.onNodeWithTag("pages").performTouchInput { click(p) }
        // A single tap counts once the double-tap timeout has passed.
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
    }

    /** One finger from `from` to `to` in small steps, as a finger moves. */
    private fun drag(from: Offset, to: Offset) {
        rule.onNodeWithTag("pages").performTouchInput {
            down(from)
            for (k in 1..10) moveTo(from + (to - from) * (k / 10f))
            up()
        }
        rule.waitForIdle()
    }

    private fun save(app: AppState): ByteArray {
        rule.waitUntil(5_000) { !app.busy }
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        return files.content.getValue(uri)
    }

    /** A tool bar button, scrolled into view first: the bar scrolls sideways at 360 dp. */
    private fun tool(tag: String) {
        rule.onNodeWithTag(tag).performScrollTo().performClick()
    }

    private fun capture(name: String) = rule.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")

    @Test
    fun aSaveSaysWhichFileItWroteAndTheMenuSharesTheDocument() {
        val app = editing()
        val box = app.pages!![0].textBoxes[0]
        app.edit(com.pagepatch.core.json.Json.parse("""{"type":"replaceText","elementId":"${box.id}","text":"Saved text"}"""))
        save(app)
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Saved latin-standard14.pdf").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("edit-more").performClick()
        rule.onNodeWithTag("edit-share").performClick()
        rule.waitForIdle()
        assertEquals(listOf("latin-standard14.pdf"), shared)
    }

    @Test
    fun aTapSelectsASecondTapEditsAndDoneAppliesTheNewText() {
        val app = editing()
        tap(app.centre("b-p0-page0-o6"))
        assertEquals("b-p0-page0-o6", app.editor.selected)
        capture("edit-selected-360x800")
        tap(app.centre("b-p0-page0-o6"))
        rule.onNodeWithTag("draft-field").performTextReplacement("Annual Report 2026")
        capture("edit-typing-360x800")
        rule.onNodeWithTag("draft-done").performClick()
        rule.waitUntil(5_000) { !app.busy }
        rule.onNodeWithTag("badge:b-p0-page0-o6").assertExists()
        assertArrayEquals(golden("s1-latin"), save(app))
    }

    @Test
    fun oneFingerOnTheSelectedBoxMovesIt() {
        val app = editing()
        val id = "b-p0-page0-o6"
        tap(app.centre(id))
        // The title would snap its bottom edge to the paragraph's top edge 3.6 pt away: the toggle turns that off.
        tool("tool-snap")
        assertFalse(app.editor.snapping)
        val from = app.centre(id)
        val scale = app.viewer.layout.scale.toFloat()
        drag(from, from + Offset(25.5f * scale, 40f * scale))
        rule.waitUntil(5_000) { app.history.ops.isNotEmpty() && !app.busy }
        assertEquals("""{"type":"moveElement","elementId":"$id","dx":25.5,"dy":-40}""", app.history.ops.single().stringify())
        assertArrayEquals(golden("move-box"), save(app))
    }

    @Test
    fun aDraggedBoxSnapsToTheNextBoxEdge() {
        val app = editing()
        val id = "b-p0-page0-o6"
        tap(app.centre(id))
        val from = app.centre(id)
        val scale = app.viewer.layout.scale.toFloat()
        drag(from, from + Offset(25.5f * scale, 40f * scale))
        rule.waitUntil(5_000) { app.history.ops.isNotEmpty() && !app.busy }
        val op = app.history.ops.single().obj
        val (title, paragraph) = app.origPages[0].textBoxes.map { it.bbox }
        // The bottom edge, 765 - 40, lands on the paragraph's top edge, 728.6, and the centre on its centre.
        assertEquals(paragraph.y1 - title.y0, op.getValue("dy").num, 1e-9)
        assertEquals((paragraph.x0 + paragraph.x1) / 2 - (title.x0 + title.x1) / 2, op.getValue("dx").num, 1e-9)
    }

    @Test
    fun addAFontFromAFileAndWriteCyrillicWithIt() {
        val app = editing()
        tool("tool-add-text")
        rule.onNodeWithTag("font-list").performScrollToNode(hasTestTag("font-add"))
        rule.onNodeWithTag("font-add").performClick()
        assertEquals(1, fontRequests)
        // The system picker's answer: a TTF from the bundled set, added as the user's own file.
        app.fontFilePicked("My Serif.ttf", File(Fixtures.root, "fonts/pt-serif/PTSerif_700Bold_Italic.ttf").readBytes())
        rule.waitForIdle()
        val mine = app.installedFonts.single { it.source == "local" }
        assertEquals(mine.postscriptName, app.editor.fontFamily)
        // The chosen font is the feedback: a snackbar would cover the text bar's Done for seconds.
        assertEquals(null, app.editor.message)
        drag(app.at(72.0, 290.0), app.at(300.0, 250.0))
        rule.onNodeWithTag("draft-field").performTextReplacement("Привіт, світ")
        rule.onNodeWithTag("draft-done").performClick()
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        assertEquals(mine.postscriptName, app.history.ops.single().obj.getValue("fontFamily").str)
        assertEquals(emptyList<String>(), app.reports.flatMap { it.warnings })
        capture("edit-font-added-360x800")
    }

    @Test
    fun aFileThatIsntAFontIsRefusedWithAMessage() {
        val app = editing()
        app.fontFilePicked("notes.ttf", "not a font".toByteArray())
        rule.waitForIdle()
        assertEquals(Res.string.font_unreadable, app.editor.message)
        assertEquals("Helvetica", app.editor.fontFamily)
        assertTrue(app.installedFonts.none { it.source == "local" })
    }

    @Test
    fun addTextWithAChosenFontInTwoDrawnBoxes() {
        val app = editing()
        tool("tool-add-text")
        rule.onNodeWithTag("sheet:fonts").assertExists()
        capture("edit-fonts-360x800")
        rule.onNodeWithTag("font:Helvetica").performClick()
        assertEquals("Helvetica", app.editor.fontFamily)
        assertEquals(12.0, app.editor.fontSize, 0.0)
        drag(app.at(72.0, 290.0), app.at(300.0, 250.0))
        rule.onNodeWithTag("draft-field").performTextReplacement("Own font text")
        rule.onNodeWithTag("draft-done").performClick()
        rule.waitUntil(5_000) { !app.busy }
        tool("tool-add-text")
        rule.onNodeWithTag("sheet:fonts").assertExists()
        rule.onNodeWithTag("font:Helvetica").performClick()
        drag(app.at(72.0, 240.0), app.at(300.0, 200.0))
        rule.onNodeWithTag("draft-field").performTextReplacement("Привет")
        rule.onNodeWithTag("draft-done").performClick()
        rule.waitUntil(5_000) { app.history.ops.size == 2 && !app.busy }
        assertArrayEquals(golden("add-text"), save(app))
    }

    @Test
    fun undoRedoAndRevertAllFromTheBarAndTheChangesSheet() {
        val app = editing()
        tap(app.centre("b-p0-page0-o16"))
        tool("tool-inspector")
        rule.onNodeWithTag("inspector-delete").performClick()
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        tap(app.centre("b-p0-page0-o6"))
        tap(app.centre("b-p0-page0-o6"))
        rule.onNodeWithTag("draft-field").performTextReplacement("Annual Report 2026")
        rule.onNodeWithTag("draft-done").performClick()
        rule.waitUntil(5_000) { app.history.ops.size == 2 && !app.busy }
        rule.onNodeWithTag("undo").performClick()
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        rule.onNodeWithTag("redo").performClick()
        rule.waitUntil(5_000) { app.history.ops.size == 2 && !app.busy }
        tool("tool-changes")
        rule.onNodeWithTag("change:0").assertExists()
        rule.onNodeWithTag("change:1").assertExists()
        capture("edit-changes-360x800")
        rule.onNodeWithTag("revert-all").performClick()
        rule.onNodeWithTag("revert-confirm").performClick()
        rule.waitUntil(5_000) { app.history.ops.isEmpty() && !app.busy }
        assertFalse("nothing left to save", app.unsaved)
        rule.onNodeWithTag("no-changes").assertExists()
        rule.onNodeWithTag("save").performClick()
        assertArrayEquals("the file is as it was", Fixtures.bytes("latin-standard14"), files.content[uri] ?: Fixtures.bytes("latin-standard14"))
        rule.onNodeWithTag("redo").performClick()
        rule.waitUntil(5_000) { app.history.ops.size == 2 && !app.busy }
        assertTrue("one redo brings every change back", app.unsaved)
    }

    @Test
    fun longPressOpensTheMenuAndBackLeavesEditMode() {
        val app = editing()
        rule.onNodeWithTag("pages").performTouchInput { longClick(app.centre("b-p0-page0-o16")) }
        rule.waitForIdle()
        rule.onNodeWithTag("box-menu").assertExists()
        capture("edit-menu-360x800")
        rule.onNodeWithTag("box-menu").assertExists()
        app.editor.duplicate(app.viewer, "b-p0-page0-o16")
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        assertEquals("addTextBox", app.history.ops.single().obj.getValue("type").str)
        rule.onNodeWithTag("back-to-viewer").performClick()
        assertEquals(Mode.VIEW, (app.screen as Screen.Viewer).mode)
        rule.onNodeWithTag("top-bar").assertExists()
    }

    @Test
    fun findAndReplaceAll() {
        val app = editing()
        tool("tool-find")
        rule.onNodeWithTag("find-input").performTextReplacement("report")
        rule.onNodeWithTag("replace-input").performTextReplacement("Review")
        assertEquals(1, app.editor.matches.size)
        rule.onNodeWithTag("replace-all").performClick()
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        assertEquals("Quarterly Review", app.pages!![0].textBoxes.first { it.id == "b-p0-page0-o6" }.text)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun expandedWindowHasTheSheetsAtTheSide() {
        val app = editing()
        tap(app.centre("b-p0-page0-o16"))
        tool("tool-inspector")
        rule.onNodeWithTag("sheet:inspector").assertExists()
        assertTrue(rule.onAllNodesWithTag("edit-toolbar").fetchSemanticsNodes().size == 1)
        capture("edit-1280x800")
    }

    /** M8: a mouse click on the pages, then the double-tap timeout, as for a tap. */
    private fun mouseClick(p: Offset) {
        rule.onNodeWithTag("pages").performMouseInput { click(p) }
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
    }

    /** The primary button held from `from` to `to`. */
    private fun mouseDrag(from: Offset, to: Offset) {
        rule.onNodeWithTag("pages").performMouseInput {
            moveTo(from)
            press()
            for (k in 1..10) moveTo(from + (to - from) * (k / 10f))
            release()
        }
        rule.waitForIdle()
    }

    private fun mouseClickOn(tag: String) {
        rule.onNodeWithTag(tag).performScrollTo().performMouseInput { click() }
        rule.waitForIdle()
    }

    /** Keys go to whatever has the focus, as from a hardware keyboard. */
    private fun keys(block: KeyInjectionScope.() -> Unit) {
        rule.onRoot().performKeyInput(block)
        rule.waitForIdle()
    }

    private fun KeyInjectionScope.ctrl(key: Key) = withKeyDown(Key.CtrlLeft) { pressKey(key) }

    private fun saveByKeys(app: AppState): ByteArray {
        rule.waitUntil(5_000) { !app.busy }
        keys { ctrl(Key.S) }
        rule.waitUntil(5_000) { !app.unsaved }
        return files.content.getValue(uri)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun mouseAndKeysFixATypoAndSave() {
        val app = editing()
        mouseClick(app.centre("b-p0-page0-o6"))
        assertEquals("b-p0-page0-o6", app.editor.selected)
        keys { pressKey(Key.Enter) }
        assertTrue("Enter edits the selected box", app.editor.draft != null)
        rule.onNodeWithTag("draft-field").performTextReplacement("Annual Report 2026")
        keys { ctrl(Key.Enter) }
        assertEquals(null, app.editor.draft)
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        assertArrayEquals(golden("s1-latin"), saveByKeys(app))
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun aMouseDragMovesTheSelectedBox() {
        val app = editing()
        val id = "b-p0-page0-o6"
        mouseClick(app.centre(id))
        mouseClickOn("tool-snap")
        assertFalse(app.editor.snapping)
        val from = app.centre(id)
        val scale = app.viewer.layout.scale.toFloat()
        mouseDrag(from, from + Offset(25.5f * scale, 40f * scale))
        rule.waitUntil(5_000) { app.history.ops.isNotEmpty() && !app.busy }
        assertEquals("""{"type":"moveElement","elementId":"$id","dx":25.5,"dy":-40}""", app.history.ops.single().stringify())
        assertArrayEquals(golden("move-box"), saveByKeys(app))
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun arrowKeysNudgeTheSelectionAndSendOneMoveWhenThePressesStop() {
        val app = editing()
        val id = "b-p0-page0-o6"
        mouseClick(app.centre(id))
        keys {
            repeat(4) { withKeyDown(Key.ShiftLeft) { pressKey(Key.DirectionDown) } }
            repeat(2) { withKeyDown(Key.ShiftLeft) { pressKey(Key.DirectionRight) } }
            repeat(5) { pressKey(Key.DirectionRight) }
        }
        // Shown at once, sent after the pause: 25 pt right, 40 pt down on screen, so -40 in PDF space.
        assertEquals(25.0, app.editor.drag!!.dx, 0.0)
        assertEquals(-40.0, app.editor.drag!!.dy, 0.0)
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        assertEquals("""{"type":"moveElement","elementId":"$id","dx":25,"dy":-40}""", app.history.ops.single().stringify())
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun addTextWithAChosenFontByMouseAndKeys() {
        val app = editing()
        keys { pressKey(Key.T) }
        rule.onNodeWithTag("sheet:fonts").assertExists()
        mouseClickOn("font:Helvetica")
        // The boxes go in the lower half of the page: PageDown brings it into the 800 dp window.
        keys { pressKey(Key.PageDown) }
        assertTrue(app.viewer.scrollY > 0)
        mouseDrag(app.at(72.0, 290.0), app.at(300.0, 250.0))
        rule.onNodeWithTag("draft-field").performTextReplacement("Own font text")
        keys { ctrl(Key.Enter) }
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        keys { pressKey(Key.T) }
        mouseClickOn("font:Helvetica")
        keys { pressKey(Key.PageDown) }
        mouseDrag(app.at(72.0, 240.0), app.at(300.0, 200.0))
        rule.onNodeWithTag("draft-field").performTextReplacement("Привет")
        keys { ctrl(Key.Enter) }
        rule.waitUntil(5_000) { app.history.ops.size == 2 && !app.busy }
        assertArrayEquals(golden("add-text"), saveByKeys(app))
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun undoAllAndRedoByKeysAndDeleteATabbedBox() {
        val app = editing()
        keys { pressKey(Key.Tab) }
        assertEquals(app.pages!![0].textBoxes[0].id, app.editor.selected)
        keys { pressKey(Key.Tab) }
        assertEquals(app.pages!![0].textBoxes[1].id, app.editor.selected)
        keys { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        assertEquals(app.pages!![0].textBoxes[0].id, app.editor.selected)
        keys { pressKey(Key.Delete) }
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        mouseClick(app.centre("b-p0-page0-o16"))
        keys { pressKey(Key.Delete) }
        rule.waitUntil(5_000) { app.history.ops.size == 2 && !app.busy }
        keys { ctrl(Key.Z) }
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        keys { ctrl(Key.Z) }
        rule.waitUntil(5_000) { app.history.ops.isEmpty() && !app.busy }
        assertFalse(app.unsaved)
        keys { withKeyDown(Key.CtrlLeft) { withKeyDown(Key.ShiftLeft) { pressKey(Key.Z) } } }
        rule.waitUntil(5_000) { app.history.ops.size == 1 && !app.busy }
        keys { ctrl(Key.Y) }
        rule.waitUntil(5_000) { app.history.ops.size == 2 && !app.busy }
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun questionMarkListsTheShortcutsAndLettersPickTools() {
        val app = editing()
        keys { withKeyDown(Key.ShiftLeft) { pressKey(Key.Slash) } }
        rule.onNodeWithTag("shortcuts").assertExists()
        capture("edit-shortcuts-1280x800")
        rule.onNodeWithTag("shortcuts").performKeyInput { pressKey(Key.Escape) }
        rule.waitForIdle()
        rule.onNodeWithTag("shortcuts").assertDoesNotExist()
        keys { pressKey(Key.B) }
        assertEquals(Tool.TABLE, app.editor.tool)
        keys { pressKey(Key.V) }
        assertEquals(Tool.SELECT, app.editor.tool)
        // In a text field the letters are typed, not taken as tools.
        mouseClickOn("tool-find")
        rule.onNodeWithTag("find-input").performMouseInput { click() }
        rule.waitForIdle()
        keys { pressKey(Key.T) }
        assertEquals(Tool.SELECT, app.editor.tool)
    }
}
