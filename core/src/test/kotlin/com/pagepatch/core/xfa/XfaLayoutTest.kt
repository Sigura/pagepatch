package com.pagepatch.core.xfa

import com.pagepatch.core.Goldens
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** M13 step 3.1: the layout gives the pages, and every field's and draw's box, UI box and value, that pdf.js gives. */
class XfaLayoutTest {
    private val fixtures = Json.parse(File(Goldens.root, "scripts/golden-cases.json").readText()).obj.getValue("xfaLayout").obj.getValue("fixtures").arr.map { it.str }

    private fun boxDiffers(a: DoubleArray, b: List<Json>) = a.indices.any { Math.abs(a[it] - b[it].num) > 0.5 }

    private fun fmt(a: DoubleArray) = a.joinToString(", ", "[", "]") { "%.2f".format(it) }

    @Test fun pagesAndBoxesAreWithinHalfAPointOfPdfJs() {
        val failures = ArrayList<String>()
        for (f in fixtures) {
            val name = f.removeSuffix(".pdf")
            val golden = Json.parse(File(Goldens.root, "golden/xfa-layout/$name.json").readText()).obj.getValue("pages").arr
            val layout = layoutXfa(loadPdf(Goldens.fixture(name).readBytes()).doc)!!
            assertEquals("$name warnings", emptyList<String>(), layout.warnings)
            assertEquals("$name pages", golden.size, layout.pages.size)
            for ((i, gp) in golden.withIndex()) {
                val page = layout.pages[i]
                assertEquals("$name page $i width", gp.obj.getValue("width").num.toInt(), page.width)
                assertEquals("$name page $i height", gp.obj.getValue("height").num.toInt(), page.height)
                val items = gp.obj.getValue("items").arr
                assertEquals("$name page $i items: ${page.items.map { it.path }}", items.size, page.items.size)
                for ((k, gi) in items.withIndex()) {
                    val o = gi.obj
                    val it = page.items[k]
                    val where = "$name page $i item $k ${o["path"]}"
                    assertEquals(where, o.getValue("kind").str, it.kind)
                    assertEquals(where, (o["path"] as? Json.Str)?.value, it.path)
                    if (boxDiffers(it.box, o.getValue("box").arr)) failures.add("$where box ${fmt(it.box)} != ${o.getValue("box").arr.map { b -> b.num }}")
                    val ui = o["ui"]
                    assertEquals("$where has a UI box", ui != null, it.ui != null)
                    if (ui != null && boxDiffers(it.ui!!, ui.arr)) failures.add("$where ui ${fmt(it.ui!!)} != ${ui.arr.map { b -> b.num }}")
                    assertEquals(where, XfaBindTest.NOT_PDFJS[it.path] ?: (o["value"] as? Json.Str)?.value, it.value)
                    assertEquals(where, (o["text"] as? Json.Str)?.value, it.text)
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /** M15: captions, accessible labels and list options, which setProperty and bindItems set from the data. */
    @Test fun turnsPastAFullCircleOrNegativeLayOutAsTheirQuarterTurn() {
        val doc = loadPdf(Goldens.fixture("xfa-rotate").readBytes()).doc
        val xml = xfaPackets(doc)!!
        fun boxes(x: String) = layoutXfa(bindXfa(parseXfa(x)!!), xfaFonts(doc)).pages.flatMap { p -> p.items.map { "${it.path} ${fmt(it.box)}" } }
        val turned = xml.replace("rotate=\"90\"", "rotate=\"450\"").replace("rotate=\"180\"", "rotate=\"540\"").replace("rotate=\"270\"", "rotate=\"-90\"")
        assertTrue(turned != xml)
        assertEquals(boxes(xml), boxes(turned))
    }

    @Test fun captionsLabelsAndOptionsAreThoseOfPdfJs() {
        var compared = 0
        for (f in fixtures) {
            val name = f.removeSuffix(".pdf")
            val golden = Json.parse(File(Goldens.root, "golden/xfa-layout/$name.json").readText()).obj.getValue("pages").arr
            val layout = layoutXfa(loadPdf(Goldens.fixture(name).readBytes()).doc)!!
            for ((i, gp) in golden.withIndex()) for ((k, gi) in gp.obj.getValue("items").arr.withIndex()) {
                val o = gi.obj
                val node = layout.pages[i].items[k].node
                val where = "$name page $i item $k ${o["path"]}"
                o["caption"]?.let { assertEquals(where, it.str, xfaCaptionText(node)); compared++ }
                o["label"]?.let { assertEquals(where, it.str, xfaAriaLabel(node)); compared++ }
                o["options"]?.let { g -> assertEquals(where, g.arr.map { p -> p.arr[0].str to p.arr[1].str }, xfaChoiceOptions(node)); compared++ }
            }
        }
        assertTrue("captions, labels and options compared: $compared", compared >= 10)
    }
}
