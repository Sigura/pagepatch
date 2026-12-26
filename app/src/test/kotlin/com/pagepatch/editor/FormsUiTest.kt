package com.pagepatch.editor

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import com.github.takahirom.roborazzi.captureRoboImage
import com.pagepatch.App
import com.pagepatch.AppState
import com.pagepatch.AppTheme
import com.pagepatch.FakeFiles
import com.pagepatch.FakeOpener
import com.pagepatch.R
import com.pagepatch.Fixtures
import com.pagepatch.Screen
import com.pagepatch.Source
import com.pagepatch.core.forms.readFields
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.recent.RecentFiles
import com.pagepatch.testApp
import com.pagepatch.viewer.ViewerState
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

/** The M11 gate in the app: forms.pdf filled by touch at 360×800 dp, saved, and its fields read back. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h800dp-xxhdpi")
class FormsUiTest {
    @get:Rule
    val rule = createComposeRule()

    private val files = FakeFiles()
    private val uri = "content://test/forms"
    private val original = Fixtures.bytes("forms")

    private fun editing(fixture: String = "forms", hasFields: Boolean = true): AppState {
        val uri = "content://test/$fixture"
        files.writable.add(uri)
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-forms", Context.MODE_PRIVATE), { setOf(uri) })
        val app = testApp(FakeOpener(bars = false), files, recent, scope = CoroutineScope(Dispatchers.Unconfined))
        app.open(Source(uri, "$fixture.pdf", writable = true))
        rule.setContent { AppTheme { App(app, onOpenPicker = {}, onOpenUrl = {}, onCopy = {}) } }
        rule.onNodeWithTag("edit").performClick()
        // A dynamic XFA form has no page models: its pages are laid out here.
        rule.waitUntil(5_000) { (app.pages != null || app.xfaForm) && (app.fields.isNotEmpty() || !hasFields && !app.busy) }
        rule.waitForIdle()
        return app
    }

    private val AppState.viewer: ViewerState get() = (screen as Screen.Viewer).state

    /** Viewport centre of a field's widget (`state`: the radio button with that on-state), scrolled into view first. */
    private fun AppState.centre(name: String, state: String? = null): Offset {
        val w = fields.first { it.name == name }.widgets.first { state == null || it.onState == state }
        rule.runOnIdle { viewer.reveal(w.pageIndex, com.pagepatch.core.Rect(w.rect[0], w.rect[1], w.rect[2], w.rect[3])) }
        rule.waitForIdle()
        val p = viewer.toViewport(w.pageIndex, (w.rect[0] + w.rect[2]) / 2, (w.rect[1] + w.rect[3]) / 2)
        return Offset(p[0].toFloat(), p[1].toFloat())
    }

    private fun tap(p: Offset) {
        rule.onNodeWithTag("pages").performTouchInput { click(p) }
        rule.mainClock.advanceTimeBy(500)
        rule.waitForIdle()
    }

    private fun applied(app: AppState, ops: Int) {
        rule.waitUntil(5_000) { app.history.ops.size == ops && !app.busy }
        rule.waitForIdle()
    }

    private fun values(bytes: ByteArray) = readFields(loadPdf(bytes).doc).fields.associate { f -> f.name to f.toPdfJs().map { it.obj.getValue("value") } }

    private fun golden(name: String) = Json.parse(File(Fixtures.root, "golden/forms/$name").readText()).obj.mapValues { (_, l) -> l.arr.map { it.obj.getValue("value") } }

    private fun capture(name: String) = rule.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")

    /** Text, check box, radio button and combo box by touch, one change undone, then saved. */
    private fun fillByTouch(app: AppState) {
        tap(app.centre("name"))
        rule.onNodeWithTag("field-input").performTextReplacement("Ada Lovelace")
        rule.onNodeWithTag("field-done").performClick()
        applied(app, 1)
        tap(app.centre("agree"))
        applied(app, 2)
        tap(app.centre("size", "2"))
        applied(app, 3)
        tap(app.centre("country"))
        rule.onNodeWithTag("field-option:Ukraine").performClick()
        applied(app, 4)
        // The typed entry the combo box allows replaces the picked one; the pick is undone first.
        rule.onNodeWithTag("undo").performClick()
        applied(app, 3)
        tap(app.centre("country"))
        rule.onNodeWithTag("field-input").performTextReplacement("Österreich")
        rule.onNodeWithTag("field-done").performClick()
        applied(app, 4)
    }

    @Test fun fillTheFormByTouchUndoOneAndSave() {
        val app = editing()
        fillByTouch(app)
        capture("forms-filled-360x800")
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        val saved = files.content.getValue(uri)
        assertArrayEquals(original, saved.copyOf(original.size))
        val filled = golden("filled.fields.json")
        val before = golden("forms.fields.json")
        val touched = setOf("name", "agree", "size", "country")
        assertEquals(before.mapValues { (k, v) -> if (k in touched) filled.getValue(k) else v }, values(saved))
    }

    @Test fun aReadOnlyFieldStaysAsItIsAndARequiredOneIsMarked() {
        val app = editing()
        tap(app.centre("member"))
        assertEquals(null, app.editor.field)
        assertEquals(0, app.history.ops.size)
        tap(app.centre("name"))
        rule.onNodeWithText("name · required").assertExists()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun tabGoesThroughTheFieldsAndSpaceTicksACheckBox() {
        val app = editing()
        val keys = { block: androidx.compose.ui.test.KeyInjectionScope.() -> Unit -> rule.onRoot().performKeyInput(block); rule.waitForIdle() }
        keys { pressKey(Key.Tab) }
        assertEquals("name", app.editor.field)
        // Typed text goes in as Tab moves on; the read-only field is skipped.
        rule.onNodeWithTag("field-input").performTextReplacement("Grace")
        keys { pressKey(Key.Tab) }
        applied(app, 1)
        assertEquals("notes", app.editor.field)
        keys { pressKey(Key.Tab) }
        keys { pressKey(Key.Tab) }
        assertEquals("city", app.editor.field)
        keys { pressKey(Key.Tab) }
        assertEquals("agree", app.editor.field)
        keys { pressKey(Key.Spacebar) }
        applied(app, 2)
        keys { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        assertEquals("city", app.editor.field)
        keys { pressKey(Key.Escape) }
        assertEquals(null, app.editor.field)
        assertEquals("Grace", app.fields.first { it.name == "name" }.value)
        assertEquals("Yes", app.fields.first { it.name == "agree" }.value)
    }

    @Test fun aCyrillicCityTheFileFontLacksShowsTheFallbackBadge() {
        val app = editing()
        tap(app.centre("city"))
        rule.onNodeWithTag("field-input").performTextReplacement("Львів")
        rule.onNodeWithTag("field-done").performClick()
        applied(app, 1)
        assertEquals(listOf("city"), app.fieldFallbacks.map { it.name })
        app.centre("city")
        rule.onNodeWithTag("field-badge:city").performClick()
        rule.onNodeWithText("Drawn with NotoSans-Regular.").assertExists()
    }

    @Test fun aHybridXfaFormFilledByTouchSavesTheValueInItsXfaDataToo() {
        val app = editing("xfa-hybrid")
        val name = "form1[0].page1[0].email[0]"
        tap(app.centre(name))
        rule.onNodeWithTag("field-input").performTextReplacement("ada@example.com")
        rule.onNodeWithTag("field-done").performClick()
        applied(app, 1)
        tap(app.centre("form1[0].page1[0].agree[0]"))
        applied(app, 2)
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        val saved = files.content.getValue("content://test/xfa-hybrid")
        assertEquals(listOf(Json.Str("ada@example.com")), values(saved)[name])
        val form = loadPdf(saved).doc.catalog.lookup("AcroForm") as com.pagepatch.core.pdf.PdfDict
        val xfa = form.lookup("XFA") as com.pagepatch.core.pdf.PdfArray
        val xml = String(com.pagepatch.core.pdf.streamBytes(xfa.lookup(5) as com.pagepatch.core.pdf.PdfStream), Charsets.ISO_8859_1)
        assertTrue(xml, "<email>ada@example.com</email>" in xml && "<agree>Yes</agree>" in xml)
    }

    @Test fun aDynamicXfaFormOpensAsItsLaidOutFormWithOnlyItsFieldsToFill() {
        val app = editing("xfa-dynamic")
        assertTrue(app.xfaForm)
        assertEquals(null, app.notice)
        assertEquals(listOf("form1[0].page1[0].name[0]"), app.fields.map { it.name })
        rule.onNodeWithTag("tool-select").assertExists()
        rule.onNodeWithTag("tool-add-text").assertDoesNotExist()
        rule.onNodeWithTag("tool-sign").assertDoesNotExist()
        rule.onNodeWithTag("tool-pages").assertDoesNotExist()
        capture("forms-xfa-dynamic-360x800")
    }

    @Test fun anXfaFormWithScriptsSaysTheyDontRun() {
        val app = editing("xfa-position")
        assertEquals(null, app.notice)
        assertEquals(2, app.xfaScripts)
        rule.onNodeWithText("This form has 2 scripts", substring = true).assertExists()
        rule.onNodeWithText("OK").performClick()
        rule.waitForIdle()
        assertEquals(0, app.xfaScripts)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun aFilledFormAtDesktopWidth() {
        val app = editing()
        fillByTouch(app)
        tap(app.centre("city"))
        capture("forms-filled-1280x800")
        assertEquals("city", app.editor.field)
    }
}
