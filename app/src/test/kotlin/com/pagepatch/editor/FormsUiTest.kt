package com.pagepatch.editor

import android.content.Context
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertTextEquals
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
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.streamBytes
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

    @Test fun anXfaFormWithScriptsSaysWhichDontRun() {
        // Its FormCalc validate runs; its JavaScript button doesn't.
        val app = editing("xfa-position")
        assertEquals(null, app.notice)
        assertEquals(1, app.xfaScripts)
        rule.onNodeWithText("This form has 1 script that doesn't run", substring = true).assertExists()
        rule.onNodeWithText("OK").performClick()
        rule.waitForIdle()
        assertEquals(0, app.xfaScripts)
    }

    private fun datasets(bytes: ByteArray): String {
        val xfa = (loadPdf(bytes).doc.catalog.lookup("AcroForm") as PdfDict).lookup("XFA") as PdfArray
        val i = (0 until xfa.size() step 2).first { (xfa.lookup(it) as? PdfString)?.decodeText() == "datasets" }
        return String(streamBytes(xfa.lookup(i + 1) as PdfStream), Charsets.ISO_8859_1)
    }

    private fun typeInto(app: AppState, name: String, value: String, ops: Int) {
        tap(app.centre(name))
        rule.onNodeWithTag("field-input").performTextReplacement(value)
        rule.onNodeWithTag("field-done").performClick()
        applied(app, ops)
    }

    /** Opens a dynamic XFA fixture past its script notice, if it has one. */
    private fun editingXfa(fixture: String): AppState {
        val app = editing(fixture)
        assertTrue(app.xfaForm)
        if (app.xfaScripts > 0) {
            rule.onNodeWithText("OK").performClick()
            rule.waitForIdle()
        }
        return app
    }

    /**
     * Fills a dynamic XFA fixture by touch, captures it, saves, and checks the datasets against
     * `golden/xfa-layout/<case>.datasets.xml`. pdf.js runs no scripts, so `xfa-flow`'s total is expected as its
     * calculate script gives it: the sum of the quantities in that file.
     */
    private fun fillXfaAndSave(fixture: String, case: String, screenshot: String, fill: (AppState) -> Unit) {
        val app = editingXfa(fixture)
        fill(app)
        capture(screenshot)
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        val saved = files.content.getValue("content://test/$fixture")
        val original = Fixtures.bytes(fixture)
        assertArrayEquals(original, saved.copyOf(original.size))
        assertEquals(withCalculatedTotal(File(Fixtures.root, "golden/xfa-layout/$case.datasets.xml").readText(Charsets.ISO_8859_1)), datasets(saved))
    }

    private fun qtySum(datasets: String) = Regex("<qty>(\\d+)</qty>").findAll(datasets).sumOf { it.groupValues[1].toInt() }

    private fun withCalculatedTotal(datasets: String) = datasets.replace(Regex("<total>[^<]*</total>"), "<total>${qtySum(datasets)}</total>")

    /**
     * `golden-cases.json`'s flow-filled case: a text field, a check button and a numeric field on a later page. The
     * case also types into the total, which its calculate script sets: the total can't be typed into here.
     */
    private fun fillFlow(app: AppState) {
        typeInto(app, "order[0].rows[0].row[0].item[0]", "Green tea", 1)
        tap(app.centre("order[0].rows[0].row[1].ok[0]"))
        applied(app, 2)
        typeInto(app, "order[0].rows[0].row[12].qty[0]", "4", 3)
        assertTrue(app.fields.first { it.name == "order[0].total[0]" }.readOnly)
    }

    /** The position-filled case: text, multi-line text, a check button, both choice lists and an exclGroup's button (Post's on value is 3). */
    private fun fillPosition(app: AppState) {
        val page = "form1[0].page1[0]"
        typeInto(app, "$page.fullName[0]", "Grace Hopper", 1)
        typeInto(app, "$page.address[0]", "12 Main St\nArlington", 2)
        tap(app.centre("$page.member[0]"))
        applied(app, 3)
        tap(app.centre("$page.plan[0]"))
        rule.onNodeWithTag("field-option:Student").performClick()
        applied(app, 4)
        tap(app.centre("$page.topics[0]"))
        rule.onNodeWithTag("field-option:Music").performClick()
        applied(app, 5)
        tap(app.centre("$page.contact[0]", "3"))
        applied(app, 6)
    }

    /**
     * The breaks-filled case: a field in an area, the table's last line on the page its overflow moved it to, and the
     * keep-together sign-off. The form lays out on 4 pages, as in pdf.js: the table runs onto page 2 under a repeated
     * header, the appendix starts the two-column page area, and its closing notes start a new content area.
     */
    private fun fillBreaks(app: AppState) {
        assertEquals(4, app.viewer.pageCount)
        typeInto(app, "report[0].intro[0].summaryBox[0].totals[0].revenue[0]", "4250", 1)
        val last = app.fields.first { it.name == "report[0].table[0].line[39].amount[0]" }
        assertEquals(1, last.widgets.first().pageIndex)
        typeInto(app, last.name, "215", 2)
        typeInto(app, "report[0].signOff[0].signedBy[0]", "Grace Hopper", 3)
    }

    @Test fun xfaBreaksFilledByTouchSaveTheDatasetsPdfJsSaves() =
        fillXfaAndSave("xfa-breaks", "breaks-filled", "forms-xfa-breaks-360x800", ::fillBreaks)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun xfaBreaksFilledByTouchAtDesktopWidth() =
        fillXfaAndSave("xfa-breaks", "breaks-filled", "forms-xfa-breaks-1280x800", ::fillBreaks)

    /** The rotate-filled case: a field turned 90°, one turned 180° and anchored at its bottom right, and one in an anchored subform. */
    private fun fillRotate(app: AppState) {
        val page = "turned[0].page1[0]"
        typeInto(app, "$page.code[0]", "ZQ-7", 1)
        typeInto(app, "$page.note[0]", "Right way up", 2)
        typeInto(app, "$page.stamp[0].stampedBy[0]", "Grace", 3)
    }

    @Test fun xfaTurnedFieldsFilledByTouchSaveTheDatasetsPdfJsSaves() =
        fillXfaAndSave("xfa-rotate", "rotate-filled", "forms-xfa-rotate-360x800", ::fillRotate)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun xfaTurnedFieldsFilledByTouchAtDesktopWidth() =
        fillXfaAndSave("xfa-rotate", "rotate-filled", "forms-xfa-rotate-1280x800", ::fillRotate)

    @Test fun xfaFlowFilledByTouchSavesTheDatasetsPdfJsSaves() =
        fillXfaAndSave("xfa-flow", "flow-filled", "forms-xfa-flow-360x800", ::fillFlow)

    @Test fun xfaChoiceListsFilledByTouchSaveTheDatasetsPdfJsSaves() =
        fillXfaAndSave("xfa-position", "position-filled", "forms-xfa-position-360x800", ::fillPosition)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun xfaFlowFilledByTouchAtDesktopWidth() =
        fillXfaAndSave("xfa-flow", "flow-filled", "forms-xfa-flow-1280x800", ::fillFlow)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun xfaChoiceListsFilledByTouchAtDesktopWidth() =
        fillXfaAndSave("xfa-position", "position-filled", "forms-xfa-position-1280x800", ::fillPosition)

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun aFilledFormAtDesktopWidth() {
        val app = editing()
        fillByTouch(app)
        tap(app.centre("city"))
        capture("forms-filled-1280x800")
        assertEquals("city", app.editor.field)
    }

    private fun recalculateTheTotal(screenshot: String) {
        val app = editingXfa("xfa-flow")
        val total = { app.fields.first { it.name == "order[0].total[0]" }.value }
        val before = qtySum(datasets(Fixtures.bytes("xfa-flow")))
        assertEquals(before.toString(), total())
        typeInto(app, "order[0].rows[0].row[3].qty[0]", "40", 1)
        // Row 3's quantity was 10.
        assertEquals((before + 30).toString(), total())
        tap(app.centre("order[0].total[0]"))
        capture(screenshot)
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        val saved = datasets(files.content.getValue("content://test/xfa-flow"))
        assertEquals(before + 30, qtySum(saved))
        assertTrue(saved, saved.contains("<total>${before + 30}</total>"))
    }

    @Test fun xfaFlowRecalculatesItsTotalWhenARowChanges() = recalculateTheTotal("forms-xfa-total-360x800")

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun xfaFlowRecalculatesItsTotalAtDesktopWidth() = recalculateTheTotal("forms-xfa-total-1280x800")

    private fun aBadAgeIsMarked(screenshot: String) {
        val app = editingXfa("xfa-position")
        val age = "form1[0].page1[0].age[0]"
        typeInto(app, age, "15", 1)
        rule.onNodeWithText("The value of “Age” isn't valid.").assertExists()
        capture(screenshot)
        rule.onNodeWithText("OK").performClick()
        rule.waitForIdle()
        assertEquals(null, app.xfaInvalid)
        typeInto(app, age, "30", 2)
        rule.onNodeWithText("The value of “Age” isn't valid.").assertDoesNotExist()
    }

    @Test fun anXfaFormSavedHereKeepsItsTypedValuesWhenOpenedAgain() {
        val uri = "content://test/xfa-position"
        val address = "form1[0].page1[0].address[0]"
        fun AppState.address() = fields.first { it.name == address }.value
        val app = editingXfa("xfa-position")
        // The address's initialize event sets it on the file as exported.
        assertEquals("Not given yet", app.address())
        typeInto(app, address, "12 Main St", 1)
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        assertEquals("12 Main St", app.address())

        app.open(Source(uri, "xfa-position.pdf", writable = true))
        rule.waitUntil(5_000) { app.screen is Screen.Viewer }
        rule.onNodeWithTag("edit").performClick()
        rule.waitUntil(5_000) { app.xfaForm && app.fields.isNotEmpty() }
        assertEquals("12 Main St", app.address())
        if (app.xfaScripts > 0) rule.onNodeWithText("OK").performClick()
        typeInto(app, "form1[0].page1[0].fullName[0]", "Grace Hopper", 1)
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        val saved = datasets(files.content.getValue(uri))
        assertTrue(saved, saved.contains("<address>12 Main St</address>"))
        assertTrue(saved, saved.contains("<fullName>Grace Hopper</fullName>"))
    }

    /**
     * M16: `xfa-picture` shows its values through their display pictures, the field bar edits them through the edit
     * picture, the typed dates are saved in the data's own format, and a postcode its validate picture can't format
     * shows the form's message.
     */
    private fun picturesByTouch(screenshot: String) {
        val app = editingXfa("xfa-picture")
        fun name(f: String) = "pictures[0].page1[0].$f[0]"
        fun value(f: String) = app.fields.first { it.name == name(f) }.value
        tap(app.centre(name("start")))
        rule.onNodeWithTag("field-input").assertTextEquals("03/05/2026")
        rule.onNodeWithTag("field-input").performTextReplacement("12/31/2026")
        rule.onNodeWithTag("field-done").performClick()
        applied(app, 1)
        typeInto(app, name("due"), "2027-01-15", 2)
        typeInto(app, name("amount"), "2500", 3)
        // The calculates read the new dates: 15 days apart, and a week after the start.
        assertEquals("15", value("days"))
        assertEquals("7 January 2027", value("weekLater"))
        assertEquals("12/31/2026", value("start"))
        capture(screenshot)
        typeInto(app, name("postcode"), "12a", 4)
        rule.onNodeWithText("Enter four digits.").assertExists()
        rule.onNodeWithText("OK").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("save").performClick()
        rule.waitUntil(5_000) { !app.unsaved }
        val saved = datasets(files.content.getValue("content://test/xfa-picture"))
        for (part in listOf("<start>2026-12-31</start>", "<due>15.01.2027</due>", "<days>15</days>", "<amount>2500</amount>", "<postcode>12a</postcode>")) {
            assertTrue(saved, saved.contains(part))
        }
    }

    @Test fun xfaPicturesShowEditAndSaveTheirFormats() = picturesByTouch("forms-xfa-picture-360x800")

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun xfaPicturesAtDesktopWidth() = picturesByTouch("forms-xfa-picture-1280x800")

    @Test fun anAgeUnder18ShowsItsValidateMessage() = aBadAgeIsMarked("forms-xfa-invalid-360x800")

    @Test
    @Config(qualifiers = "w1280dp-h800dp-mdpi")
    fun anAgeUnder18ShowsItsValidateMessageAtDesktopWidth() = aBadAgeIsMarked("forms-xfa-invalid-1280x800")
}
