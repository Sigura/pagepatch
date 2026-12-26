package com.pagepatch.core.forms

import com.pagepatch.core.Goldens
import com.pagepatch.core.TestFonts
import com.pagepatch.core.edit.EditOp
import com.pagepatch.core.edit.applyEdits
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.streamBytes
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Hybrid XFA: fills reach the XFA datasets as pdf.js writes them; dynamic XFA is told apart. */
class XfaTest {
    private val original = Goldens.fixture("xfa-hybrid").readBytes()
    private val fill = Json.parse(File(Goldens.root, "scripts/golden-cases.json").readText()).obj.getValue("xfa").obj.getValue("fill").obj

    private fun op(name: String, value: Json) = EditOp.parse(Json.obj("type" to Json.Str("fillField"), "name" to Json.Str(name), "value" to value))

    private fun values(bytes: ByteArray) = readFields(loadPdf(bytes).doc).fields.associate { f -> f.name to f.toPdfJs().map { it.obj.getValue("value") } }

    private fun datasets(bytes: ByteArray): String {
        val doc = loadPdf(bytes).doc
        val xfa = (doc.catalog.lookup("AcroForm") as PdfDict).lookup("XFA") as PdfArray
        val i = (0 until xfa.size() step 2).first { text(xfa.lookup(it)) == "datasets" }
        return String(streamBytes(xfa.lookup(i + 1) as PdfStream), Charsets.ISO_8859_1)
    }

    @Test fun fillingTheHybridFormWritesTheDatasetsPdfJsWrites() {
        val r = applyEdits(original, fill.map { (k, v) -> op(k, v) }, TestFonts)
        assertArrayEquals(original, r.bytes.copyOf(original.size))
        val golden = Json.parse(File(Goldens.root, "golden/xfa/hybrid-filled.fields.json").readText()).obj.mapValues { (_, l) -> l.arr.map { it.obj.getValue("value") } }
        assertEquals(golden, values(r.bytes))
        // pdf.js reads the datasets as Latin-1, so the unfilled "Café" comes out as the UTF-8 bytes' chars; we keep the é.
        val pdfJs = File(Goldens.root, "golden/xfa/hybrid-filled.datasets.xml").readText(Charsets.ISO_8859_1)
        assertTrue(pdfJs.contains("<city>Caf&#xC3;&#xA9;</city>"))
        assertEquals(pdfJs.replace("<city>Caf&#xC3;&#xA9;</city>", "<city>Caf&#xE9;</city>"), datasets(r.bytes))
        // Only the Cyrillic name's fallback font is reported: every path found its node.
        assertEquals(listOf("form1[0].page1[0].name[0]"), r.fieldFallbacks.map { it.name })
        assertEquals(1, r.warnings.size)
    }

    @Test fun theLastFillWinsInTheDatasetsAndAnUntickedBoxIsEmpty() {
        val p = "form1[0].page1[0]."
        val r = applyEdits(original, listOf(op(p + "name[0]", Json.Str("First")), op(p + "agree[0]", Json.Bool(true)), op(p + "name[0]", Json.Str("Second")), op(p + "agree[0]", Json.Bool(false))), TestFonts)
        val xml = datasets(r.bytes)
        assertTrue(xml, xml.contains("<name>Second</name>") && xml.contains("<agree></agree>"))
        // Fields that weren't filled keep their data.
        assertTrue(xml, xml.contains("<notes>Tom &amp; Jerry &lt;cats&gt;</notes>") && xml.contains("<country>France</country>"))
    }

    @Test fun aDynamicXfaFormIsXfaOnlyAndAHybridOneIsNot() {
        val pdfJs = Json.parse(File(Goldens.root, "golden/xfa/formInfo.json").readText()).obj
        for (name in listOf("xfa-hybrid", "xfa-dynamic")) {
            val info = readFields(loadPdf(Goldens.fixture(name).readBytes()).doc)
            assertTrue(name, info.xfa)
            assertEquals(name, (pdfJs.getValue("$name.pdf").obj.getValue("isPureXfa") as Json.Bool).value, info.xfaOnly)
        }
        assertEquals(0, readFields(loadPdf(Goldens.fixture("xfa-dynamic").readBytes()).doc).fields.size)
        // The M13 fixtures, which pdf.js lays out as pure XFA (golden/xfa-layout/).
        for (name in listOf("xfa-flow", "xfa-position", "xfa-rich", "xfa-table")) {
            assertTrue(name, File(Goldens.root, "golden/xfa-layout/$name.json").isFile)
            assertTrue(name, readFields(loadPdf(Goldens.fixture(name).readBytes()).doc).xfaOnly)
        }
        for (f in Goldens.fixtures().filter { !it.name.startsWith("xfa-") }) assertFalse(f.name, readFields(loadPdf(f.readBytes()).doc).xfaOnly)
    }
}
