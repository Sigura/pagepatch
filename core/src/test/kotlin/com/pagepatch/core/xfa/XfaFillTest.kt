package com.pagepatch.core.xfa

import com.pagepatch.core.Goldens
import com.pagepatch.core.TestFonts
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.applyEdits
import com.pagepatch.core.forms.FieldType
import com.pagepatch.core.forms.readFields
import com.pagepatch.core.forms.text
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.streamBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** M13 step 3.2: the in-memory form of a dynamic XFA file is filled as an AcroForm, and the values reach the datasets as pdf.js saves them. */
class XfaFillTest {
    private val cases = Json.parse(File(Goldens.root, "scripts/golden-cases.json").readText()).obj.getValue("xfaLayout").obj

    private fun op(name: String, value: Json) = EditOp.parse(Json.obj("type" to Json.Str("fillField"), "name" to Json.Str(name), "value" to value))

    private fun datasets(bytes: ByteArray): ByteArray {
        val doc = loadPdf(bytes).doc
        val xfa = (doc.catalog.lookup("AcroForm") as PdfDict).lookup("XFA") as PdfArray
        val i = (0 until xfa.size() step 2).first { text(xfa.lookup(it)) == "datasets" }
        return streamBytes(xfa.lookup(i + 1) as PdfStream)
    }

    /**
     * The ops M11's fill UI makes for a case on the in-memory form: a text or a choice for its field, true or false
     * for a check box, and for a radio button of an exclGroup the button's on state in the group's field. A
     * calculated field (`xfa-flow`'s total) is read-only there: the UI makes no op for it.
     */
    private fun ops(original: ByteArray, fill: Map<String, Json>): List<EditOp> {
        val fields = readFields(loadPdf(xfaFormPdf(original)!!).doc).fields.associateBy { it.name }
        val items = layoutXfa(loadPdf(original).doc)!!.pages.flatMap { it.items }.associateBy { it.path }
        return fill.mapNotNull { (path, v) ->
            val f = fields[path]
            if (f != null && f.readOnly) {
                assertEquals(path, "order[0].total[0]", path)
                null
            } else if (f != null) {
                when (f.type) {
                    FieldType.TEXT, FieldType.COMBO -> assertTrue(path, v is Json.Str)
                    FieldType.CHECKBOX -> assertTrue(path, v is Json.Bool)
                    else -> throw AssertionError("$path is a ${f.type}")
                }
                op(path, v)
            } else {
                val group = fields.getValue(path.substringBeforeLast('.'))
                assertEquals(path, FieldType.RADIO, group.type)
                val on = checkValues(items.getValue(path).node).first
                assertTrue("$path's on state $on is a widget of ${group.name}", group.widgets.any { it.onState == on })
                op(group.name, Json.Str(on))
            }
        }
    }

    @Test fun fillingTheInMemoryFormGivesTheDatasetsPdfJsSaves() {
        for (c in cases.getValue("fills").arr.map { it.obj }) {
            val name = c.getValue("name").str
            val original = Goldens.fixture(c.getValue("fixture").str.removeSuffix(".pdf")).readBytes()
            val r = applyEdits(original, ops(original, c.getValue("fill").obj), TestFonts)
            assertEquals(name, emptyList<String>(), r.warnings)
            assertArrayEquals("$name: an incremental update", original, r.bytes.copyOf(original.size))
            // pdf.js runs no scripts: xfa-flow's total is expected as its calculate script gives it, the sum of the quantities.
            val golden = String(File(Goldens.root, "golden/xfa-layout/$name.datasets.xml").readBytes(), Charsets.ISO_8859_1)
            val qty = Regex("<qty>(\\d+)</qty>").findAll(golden).sumOf { it.groupValues[1].toInt() }
            val expected = golden.replace(Regex("<total>[^<]*</total>"), "<total>$qty</total>")
            assertEquals(name, expected, String(datasets(r.bytes), Charsets.ISO_8859_1))
        }
    }

    @Test fun theInMemoryFormHasAPageForEveryLaidOutPageAndAFieldForEveryFillableField() {
        for (f in cases.getValue("fixtures").arr.map { it.str.removeSuffix(".pdf") }) {
            val original = Goldens.fixture(f).readBytes()
            val layout = layoutXfa(loadPdf(original).doc)!!
            val view = loadPdf(xfaFormPdf(original)!!).doc
            assertEquals(f, layout.pages.size, view.pageCount())
            val fillable = layout.pages.flatMap { it.items }.filter { it.kind == "field" && it.path != null && uiKind(it.node) !in setOf("button", "signature", "imageEdit", "barcode") }
            val names = fillable.map { acroName(it.node, it.path)!! }.distinct().sorted()
            assertEquals(f, names, readFields(view).fields.map { it.name }.sorted())
        }
    }

    @Test fun aFormFilledOnceIsLaidOutFromItsNewData() {
        val original = Goldens.fixture("xfa-flow").readBytes()
        val r = applyEdits(original, listOf(op("order[0].rows[0].row[0].item[0]", Json.Str("Green tea"))), TestFonts)
        val fields = readFields(loadPdf(xfaFormPdf(r.bytes)!!).doc).fields.associateBy { it.name }
        assertEquals("Green tea", fields.getValue("order[0].rows[0].row[0].item[0]").value)
    }
}
