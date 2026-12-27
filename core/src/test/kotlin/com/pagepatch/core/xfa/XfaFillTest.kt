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

    /** M15: xfa-extras's arcs, rounded rectangle, colours, button and image field are in the page content. */
    @Test fun theExtrasAreDrawnInTheirColours() {
        val view = loadPdf(xfaFormPdf(Goldens.fixture("xfa-extras").readBytes(), com.pagepatch.core.forms.PngDecoder)!!).doc
        val page = view.page(0).node
        val content = String(streamBytes(page.lookup("Contents") as PdfStream), Charsets.ISO_8859_1)
        // Colour operators as 0-255 triples, as the template writes them.
        val colours = Regex("([\\d.]+) ([\\d.]+) ([\\d.]+) (RG|rg)").findAll(content)
            .map { m -> (1..3).map { Math.round(m.groupValues[it].toDouble() * 255).toInt() } + listOf(if (m.groupValues[4] == "RG") 1 else 0) }.toSet()
        fun stroke(r: Int, g: Int, b: Int) = assertTrue("stroke $r,$g,$b", listOf(r, g, b, 1) in colours)
        fun fill(r: Int, g: Int, b: Int) = assertTrue("fill $r,$g,$b", listOf(r, g, b, 0) in colours)
        stroke(200, 0, 0); fill(255, 230, 230) // the circle
        stroke(0, 120, 0) // the quarter arc
        stroke(0, 0, 160); fill(230, 240, 255) // the rounded card
        fill(180, 0, 0); fill(255, 250, 220) // the warning's text and edges, and its fill
        fill(0, 70, 140) // the heading's text
        stroke(0, 0, 120); fill(200, 215, 245) // the button
        // An ellipse is four curves, the quarter arc one, the card's corners four.
        assertTrue(content, Regex(" c\\b").findAll(content).count() >= 9)
        val xobjects = (page.lookup("Resources") as PdfDict).lookup("XObject") as PdfDict
        assertEquals("the photo field's image", 1, xobjects.keys().size)
    }

    /** M17: xfa-rotate's turned draws are painted in a turned frame, and a turned field's appearance is turned into its rectangle. */
    @Test fun turnedItemsAreDrawnTurned() {
        val original = Goldens.fixture("xfa-rotate").readBytes()
        val layout = layoutXfa(loadPdf(original).doc)!!
        val view = loadPdf(xfaFormPdf(original)!!).doc
        val page = view.page(0).node
        val content = String(streamBytes(page.lookup("Contents") as PdfStream), Charsets.ISO_8859_1)
        // rotate="90" in PDF space: x along the page's y.
        assertTrue(content, Regex("q 0 1 -1 0 [\\d.]+ [\\d.]+ cm").containsMatchIn(content))
        val h = layout.pages[0].height.toDouble()
        val annots = page.lookup("Annots") as PdfArray
        fun widget(name: String) = (0 until annots.size()).map { annots.lookup(it) as PdfDict }.first { text(it.lookup("T")) == name }
        fun nums(o: Any?) = (o as PdfArray).let { a -> (0 until a.size()).map { (a.lookup(it) as com.pagepatch.core.pdf.PdfNumber).value } }
        for ((field, turn) in listOf("code" to 90, "note" to 180)) {
            val name = "turned[0].page1[0].$field[0]"
            val ui = layout.pages[0].items.first { it.path == name }.ui!!
            val w = widget(name)
            assertEquals(name, listOf(ui[0], h - ui[1] - ui[3], ui[0] + ui[2], h - ui[1]).map { Math.round(it * 100) }, nums(w.lookup("Rect")).map { Math.round(it * 100) })
            assertEquals(name, turn.toDouble(), ((w.lookup("MK") as PdfDict).lookup("R") as com.pagepatch.core.pdf.PdfNumber).value, 0.0)
            val ap = ((w.lookup("AP") as PdfDict).lookup("N") as PdfStream).dict
            val bbox = nums(ap.lookup("BBox"))
            // The appearance is drawn unturned: 60 mm wide and 9 mm high, as the template gives the field.
            assertEquals(name, listOf(170.08, 25.51), listOf(bbox[2], bbox[3]).map { Math.round(it * 100) / 100.0 })
            assertEquals(name, if (turn == 90) listOf(0.0, 1.0, -1.0, 0.0) else listOf(-1.0, 0.0, 0.0, -1.0), nums(ap.lookup("Matrix")).take(4).map { it + 0.0 })
        }
    }

    @Test fun aFormFilledOnceIsLaidOutFromItsNewData() {
        val original = Goldens.fixture("xfa-flow").readBytes()
        val r = applyEdits(original, listOf(op("order[0].rows[0].row[0].item[0]", Json.Str("Green tea"))), TestFonts)
        val fields = readFields(loadPdf(xfaFormPdf(r.bytes)!!).doc).fields.associateBy { it.name }
        assertEquals("Green tea", fields.getValue("order[0].rows[0].row[0].item[0]").value)
    }
}
