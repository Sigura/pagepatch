package com.pagepatch.core.forms

import com.pagepatch.core.Goldens
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** M11: the fields of forms.pdf as pdf.js's getFieldObjects gives them (golden/forms). */
class FieldsTest {
    private fun golden(name: String) = Json.parse(File(Goldens.root, "golden/forms/$name").readText())

    /** pdf.js's entries, cut to the keys `toPdfJs` gives, per field name. */
    private fun expected(name: String): Map<String, List<Json>> = golden(name).obj.mapValues { (_, list) ->
        list.arr.map { w -> Json.obj(*w.obj.entries.filter { it.key in KEYS }.map { it.key to it.value }.toTypedArray()) }
    }

    private fun actual(bytes: ByteArray): Map<String, List<Json>> =
        readFields(loadPdf(bytes).doc).fields.associate { f -> f.name to f.toPdfJs().map { w -> Json.obj(*w.obj.entries.sortedBy { KEYS.indexOf(it.key) }.map { it.key to it.value }.toTypedArray()) } }

    private fun sorted(m: Map<String, List<Json>>) = m.mapValues { (_, l) -> l.map { w -> Json.obj(*w.obj.entries.sortedBy { KEYS.indexOf(it.key) }.map { it.key to it.value }.toTypedArray()) } }

    private fun assertSame(golden: String, bytes: ByteArray) {
        val want = sorted(expected(golden))
        val got = actual(bytes)
        assertEquals(want.keys.toList(), got.keys.toList())
        for (k in want.keys) assertNull("$golden $k", Goldens.firstDiff(k, Json.Arr(want.getValue(k)), Json.Arr(got.getValue(k))))
    }

    @Test fun theFieldsOfFormsPdfAreWhatPdfJsReads() {
        assertSame("forms.fields.json", Goldens.fixture("forms").readBytes())
        val info = readFields(loadPdf(Goldens.fixture("forms").readBytes()).doc)
        // pdf.js doesn't list /Ff's Required bit: the fixture sets it on "name" only.
        assertEquals(listOf("name"), info.fields.filter { it.required }.map { it.name })
        assertEquals(emptyList<String>(), info.scripted)
        assertEquals(emptyList<String>(), info.skipped)
        assertFalse(info.xfa)
    }

    @Test fun theFileThatPdfJsFilledReadsBackWithItsValues() =
        assertSame("filled.fields.json", File(Goldens.root, "golden/forms/filled.pdf").readBytes())

    @Test fun filesWithoutAFormHaveNoFields() {
        for (f in Goldens.fixtures().filter { it.name !in setOf("forms.pdf", "signature.pdf", "xfa-hybrid.pdf") }) assertEquals(f.name, 0, readFields(loadPdf(f.readBytes()).doc).fields.size)
        // signature.pdf (M12): its signature field is skipped, its text field is read.
        val sig = readFields(loadPdf(Goldens.fixture("signature").readBytes()).doc)
        assertEquals(listOf("tenant"), sig.fields.map { it.name })
        assertEquals(listOf("signature"), sig.skipped)
    }

    @Test fun aPointFindsItsWidgetAndTabSkipsTheReadOnlyField() {
        val fields = readFields(loadPdf(Goldens.fixture("forms").readBytes()).doc).fields
        assertEquals("name", widgetAt(fields, 0, 300.0, 770.0, 0.0)?.first?.name)
        // The "L" radio button is 16 pt wide: a touch 5 pt off still hits it with 6 pt of slop.
        assertEquals("2", widgetAt(fields, 0, 321.5, 458.0, 6.0)?.second?.onState)
        assertNull(widgetAt(fields, 0, 30.0, 30.0, 6.0))
        assertEquals("city", stepField(fields, "code", back = false)?.name)
        assertEquals("color", stepField(fields, null, back = true)?.name)
        assertEquals("name", stepField(fields, "color", back = false)?.name)
    }

    private companion object {
        val KEYS = listOf("value", "defaultValue", "exportValues", "multiline", "charLimit", "comb", "editable", "name", "rect", "numItems", "multipleSelection", "items", "type")
    }
}
