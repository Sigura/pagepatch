package com.pagepatch.core.edit

import com.pagepatch.core.Goldens
import com.pagepatch.core.Rect
import com.pagepatch.core.TestFonts
import com.pagepatch.core.arrangePdf
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.core.model.pageContentBytes
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Port of the table paging cases of pdf-core/test/edit.test.ts. pdf.js's text items are our analyzer's runs,
 * baselines rounded to 0.01 as there. Left out: the render comparisons (border edges of a cut table, the JPEG
 * scan pieces) and the Form XObject half of the copy case (it builds its input with pdf-lib's embedPdf).
 */
class PagingTest {
    private fun fixture(name: String) = Goldens.fixture(name.removeSuffix(".pdf")).readBytes()
    private fun apply(bytes: ByteArray, json: List<String>) = applyEdits(bytes, json.map { EditOp.parse(Json.parse(it)) }, TestFonts)

    class Item(val str: String, val y: Double)
    private fun pageTexts(bytes: ByteArray): List<List<Item>> = analyzeDocument(loadPdf(bytes).doc).map { a ->
        a.interp.runs.filter { it.text.isNotBlank() }.map { Item(it.text, (it.origin[1] * 100).roundToInt() / 100.0) }
    }
    private fun List<Item>.at(s: String) = filter { it.str == s }.map { it.y }
    private fun List<Item>.strs() = map { it.str }

    private fun close(expected: Double, actual: Double, digits: Int) =
        assertTrue("expected $expected, got $actual", abs(expected - actual) < Math.pow(10.0, -digits.toDouble()) / 2)

    private fun body(n: Int) = "Body paragraph line $n of the page."
    private val under = "Line under the table."
    private val original by lazy { fixture("paged-table.pdf") }
    private val t by lazy { analyzeDocument(loadPdf(original).doc)[0].model.tables[0] }
    private val long = (1..9).joinToString(" ") { "Long cell line $it" }
    private fun cell() = """{"type":"setCellText","tableId":"${t.id}","row":2,"col":0,"text":"$long"}"""
    private fun rows(n: Int) = List(n) { """{"type":"tableInsertRow","tableId":"${t.id}","index":3,"position":"below"}""" }
    private fun prefix(original: ByteArray, bytes: ByteArray) = assertArrayEquals(original, bytes.copyOfRange(0, original.size))

    @Test fun pushedContentContinuesAtTheTopOfTheNextPage() {
        val res = apply(original, listOf(cell()))
        assertEquals(emptyList<Any>(), res.overflows)
        val before = pageTexts(original)
        val after = pageTexts(res.bytes)
        // Each string once per page: clipped-away copies are removed from the text layer.
        for (p in after) assertEquals(p.size, p.map { "${it.str}@${it.y}" }.toSet().size)
        assertEquals(emptyList<Double>(), after[0].at(under))
        assertEquals(listOf(before[1].at(body(1))[0]), after[1].at(under))
        for (page in 0..1) {
            assertEquals(before[page].at("Quarterly report"), after[page].at("Quarterly report"))
            assertEquals(before[page].at("Page ${page + 1}"), after[page].at("Page ${page + 1}"))
        }
        val shift = before[1].at(body(1))[0] - after[1].at(body(1))[0]
        assertTrue("shift $shift", shift > 12)
        for (n in 1..8) close(before[1].at(body(n))[0] - shift, after[1].at(body(n))[0], 2)
        // The model keeps the moved box's id, on the page that shows it.
        val box = res.pages[1].textBoxes.first { it.text == under }
        assertEquals(analyzeDocument(loadPdf(original).doc)[0].model.textBoxes.first { it.text == under }.id, box.id)
        assertEquals(1, res.pages[1].flowIn?.size)
    }

    @Test fun arrangePagesFlowFollowsTheDisplayOrderOntoAnAppendedBlank() {
        val order = listOf(0 to null, 2 to null, 1 to 90)
        val arrange = """{"type":"arrangePages","order":[{"page":0},{"page":2},{"page":1,"rotate":90}],"blanks":[{"width":300,"height":400}]}"""
        val res = apply(original, listOf(cell(), arrange))
        assertEquals(emptyList<Any>(), res.overflows)
        assertEquals(3, res.pages.size)
        assertTrue(res.pages[2].textBoxes.map { it.text }.contains(under))
        assertFalse(res.pages[1].textBoxes.map { it.text }.contains(under))
        val before = pageTexts(original)
        val edited = pageTexts(res.bytes)
        assertEquals(before[1].first { it.str == body(1) }.y, edited[1].first { it.str == body(1) }.y, 0.0)

        val out = arrangePdf(res.bytes, order)
        prefix(res.bytes, out)
        val doc = loadPdf(out).doc
        val src = loadPdf(original).doc
        val w = src.page(0).width().roundToInt()
        assertEquals(listOf(listOf(w, 0), listOf(300, 0), listOf(w, 90)), doc.pages().map { listOf(it.width().roundToInt(), it.rotation().toInt()) })
        assertEquals(src.context.trailerInfo.info?.toString(), doc.context.trailerInfo.info?.toString())
        val texts = pageTexts(out)
        assertTrue(texts[1].strs().contains(under))
        assertTrue(texts[2].strs().contains(body(1)))
        assertEquals(1, loadPdf(arrangePdf(res.bytes, listOf(1 to null))).doc.pageCount())
    }

    @Test fun arrangePagesCopyIsItsOwnEditPage() {
        val original = fixture("latin-standard14.pdf")
        val arrange = """{"type":"arrangePages","order":[{"page":0},{"page":2},{"page":1}],"blanks":[{"copy":0}]}"""
        val res0 = apply(original, listOf(arrange))
        assertEquals(3, res0.pages.size)
        val src = res0.pages[0].textBoxes.first { it.text == "Quarterly Report" }
        val copy = res0.pages[2].textBoxes.first { it.text == "Quarterly Report" }
        assertNotEquals(src.id, copy.id)
        val res = apply(original, listOf(arrange, """{"type":"replaceText","elementId":"${copy.id}","text":"Copy Report"}"""))
        assertEquals(1, res.reports.size)
        assertEquals(listOf(copy.id, 2, "original"), res.reports[0].let { listOf(it.elementId, it.pageIndex, it.strategy) })
        prefix(original, res.bytes)
        val texts = pageTexts(arrangePdf(res.bytes, listOf(0 to null, 2 to null, 1 to null))).map { it.strs() }
        assertTrue(texts[0].contains("Quarterly Report"))
        assertTrue(texts[1].contains("Copy Report"))
        assertFalse(texts[2].contains("Copy Report"))
        assertFalse(texts[0].contains("Copy Report"))
        try {
            apply(original, listOf(arrange.replace("\"copy\":0", "\"copy\":2")))
            fail("expected a rejected copy")
        } catch (e: Exception) {
            assertTrue(e.message, Regex("page 3 to copy does not exist").containsMatchIn(e.message.orEmpty()))
        }
    }

    @Test fun aCopySharesImagesWithItsSource() {
        val scan = fixture("paged-scan.pdf")
        val n = loadPdf(scan).doc.pageCount()
        val copied = apply(scan, listOf("""{"type":"arrangePages","order":[{"page":0},{"page":$n}],"blanks":[{"copy":0}]}"""))
        val doc = loadPdf(copied.bytes).doc
        fun images(k: Int): List<String> {
            val xo = doc.page(k).node.resources()!!.lookup("XObject") as PdfDict
            return xo.entries().filter { (name, _) -> ((xo.lookup(name) as PdfStream).dict.get("Subtype") as? PdfName)?.decodeText() == "Image" }.map { (_, v) -> v.toString() }
        }
        assertTrue(images(0).isNotEmpty())
        assertEquals(images(0), images(n))
        assertTrue(copied.bytes.size - scan.size < 2000)
    }

    @Test fun pastTheLastPageNeedsPageUntilTheUserPicks() {
        val rows = rows(30)
        val ask = apply(original, rows)
        assertEquals(2, ask.pages.size)
        assertEquals(1, ask.overflows.size)
        assertEquals(listOf(1, true), ask.overflows[0].let { listOf(it.pageIndex, it.needsPage) })

        val copy = apply(original, rows + """{"type":"setPageFlow","newPages":"copy"}""")
        assertEquals(emptyList<Any>(), copy.overflows)
        assertEquals(3, copy.pages.size)
        val parts = copy.pages.map { p -> p.tables.filter { it.id == t.id } }
        assertEquals(1, parts[0].size)
        assertEquals(1, parts[1].size)
        assertEquals(t.rows.size + 30, parts[0][0].rows.size + parts[1][0].rows.size)
        assertEquals(true, copy.pages[2].added)
        val before = pageTexts(original)
        val page3 = pageTexts(copy.bytes)[2]
        for (s in listOf("Quarterly report", "Page 2")) assertEquals(before[1].at(s), page3.at(s))
        // The new page's body starts where the last page's did.
        close(before[1].first { it.str == body(1) }.y, page3.first { it.str == body(1) }.y, 2)

        val empty = apply(original, rows + """{"type":"setPageFlow","newPages":"empty"}""")
        val e3 = pageTexts(empty.bytes)[2]
        assertFalse(e3.any { it.str == "Quarterly report" || it.str == "Page 2" })
        assertEquals(8, e3.count { it.str.startsWith("Body paragraph") })

        // Incremental: the original is a prefix, the new page is in the page tree, and the result reopens.
        prefix(original, copy.bytes)
        val reopened = analyzeDocument(loadPdf(copy.bytes).doc)
        assertEquals(3, reopened.size)
        assertTrue(reopened[2].model.textBoxes.joinToString("\n") { it.text }.contains(body(8)))
    }

    @Test fun aCutTableAsksAboutItsHeaderRows() {
        val rows = rows(60)
        val ask = apply(original, rows)
        // Cut onto page 2 and again onto the new pages: the table is asked about once, at its first cut.
        assertEquals(listOf(t.id to 1), ask.continuations.map { it.tableId to it.pageIndex })
        val flow = """{"type":"setPageFlow","newPages":"copy"}"""
        fun run(repeat: Boolean) = apply(original, rows + flow + """{"type":"tableContinuation","tableId":"${t.id}","repeatHeader":$repeat}""")
        val yes = run(true)
        val no = run(false)
        assertEquals(emptyList<Any>(), yes.continuations)
        assertEquals(emptyList<Any>(), no.continuations)
        val headerH = t.rows[0].y1 - t.rows[0].y0
        fun item(texts: List<List<Item>>) = texts.map { p -> p.count { it.str == "Item" } }
        val yesTexts = pageTexts(yes.bytes)
        assertEquals(listOf(1, 0, 0, 0), item(pageTexts(no.bytes)))
        assertEquals(listOf(1, 1, 1, 1), item(yesTexts))
        for (k in 1..3) {
            val piece = yes.pages[k].tables.first { it.id == t.id }
            assertEquals(0, piece.rows[0].index)
            assertEquals("Item", piece.cells.first { it.row == 0 && it.col == 0 }.text)
            close(piece.rows[0].y0, piece.rows[1].y1, 1)
            if (k == 1) {
                // Where the part without a header starts, the header now sits; the rows move down by its height.
                val plain = no.pages[1].tables.first { it.id == t.id }
                close(plain.rows[0].y1, piece.rows[0].y1, 1)
                close(plain.rows[0].y1 - headerH, piece.rows[1].y1, 1)
            }
            // The header's text sits at the top of the continued part, above its rows.
            val yItem = yesTexts[k].first { it.str == "Item" }.y
            assertTrue(yItem > piece.rows[1].y1)
            assertTrue(yItem < piece.rows[0].y1)
        }
        assertEquals(t.rows.size + 60 + 3, yes.pages.sumOf { it.tables[0].rows.size })
    }

    @Test fun aHeaderRowThatWouldEndAPageGoesToTheNextPage() {
        val view = Rect(0.0, 0.0, 595.0, 842.0)
        fun row(n: Int, y0: Double, oy0: Double) = FlowUnit(y0, y0 + 20, Span(oy0, oy0 + 20), table = true, pushed = true, tableId = "t", row = n)
        fun text(y0: Double) = FlowUnit(y0, y0 + 20, Span(y0, y0 + 20))
        // The table grew above, so its header row (72..92) still fits over the body bottom (70) but its first row doesn't.
        val next = FlowPage(view, listOf(text(740.0), text(400.0)))
        val pages = listOf(FlowPage(view, listOf(text(740.0), row(0, 72.0, 110.0), row(1, 52.0, 90.0), row(2, 32.0, 70.0)), headers = mapOf("t" to Span(72.0, 92.0))), next)
        val plan = planFlow(pages, null)
        assertEquals(emptyList<FlowSplit>(), plan.splits)
        val p0 = plan.pages[0]!!.draws.filter { it.src == 0 && it.dy == 0.0 }
        assertTrue(p0.minOf { it.y0 } > 92)
        val header = plan.pages[1]!!.draws.first { it.src == 0 && it.y0 <= 72 && it.y1 >= 92 }
        close(760.0 - 92, header.dy, 6)
        // Unchanged when the first row fits under the header too: the table is cut below it.
        val fits = planFlow(listOf(FlowPage(view, listOf(text(740.0), row(0, 92.0, 130.0), row(1, 72.0, 110.0), row(2, 52.0, 90.0)), headers = mapOf("t" to Span(92.0, 112.0))), next), null)
        assertEquals(listOf(FlowSplit("t", 1)), fits.splits)
    }

    @Test fun aCopiedPageNumberFooterIsReportedAndLeftOutWhenAsked() {
        val rows = rows(30)
        val ask = apply(original, rows)
        assertEquals(listOf(1, true, "Page 2"), ask.overflows[0].let { listOf(it.pageIndex, it.needsPage, it.pageNumber) })
        val omit = apply(original, rows + """{"type":"setPageFlow","newPages":"copy","pageNumbers":"omit"}""")
        val texts = pageTexts(omit.bytes)
        assertFalse(texts[2].any { it.str == "Page 2" })
        assertEquals(1, texts[2].count { it.str == "Quarterly report" })
        assertEquals(1, texts[1].count { it.str == "Page 2" })
    }

    @Test fun scannedPageAsksForAMeasuredLayoutThenCopiesTheScanBands() {
        val original = fixture("paged-scan.pdf")
        val xs = listOf(60, 220, 340, 460, 535)
        val ys = listOf(230, 206, 182, 158, 134)
        fun grey(v: Int) = """{"space":"gray","values":[${Json.Num(v / 255.0).stringify()}]}"""
        val vertices = ys.joinToString(",", "[", "]") { y -> xs.joinToString(",", "[", "]") { x -> """{"x":$x,"y":$y,"snapped":true}""" } }
        val define = """{"type":"defineTable","tableId":"t-scan","pageIndex":0,"spans":[],"vertices":$vertices,"borderWidth":1.5,"headerRows":1,"origin":"raster","raster":{"paper":${grey(246)},"ink":${grey(50)}}}"""
        val rows = List(6) { """{"type":"tableInsertRow","tableId":"t-scan","index":3,"position":"below"}""" }
        val first = apply(original, listOf(define) + rows).overflows
        assertEquals("""[{"pageIndex":0,"by":0,"needsLayout":[0]}]""", Json.Arr(first.map { it.toJson() }).stringify())
        // Deleting a row only moves the content below up, which can't leave the page: no layout needed.
        assertEquals(emptyList<Any>(), apply(original, listOf(define, """{"type":"tableDeleteRow","tableId":"t-scan","index":2}""")).overflows)
        val lines = listOf(798 to 808) + (0 until 16).map { 740 - it * 16 to 748 - it * 16 } + listOf(100 to 108, 28 to 38)
        val layout = """{"type":"scanLayout","pageIndex":0,"lines":${lines.joinToString(",", "[", "]") { (a, b) -> """{"y0":$a,"y1":$b}""" }},"paper":${grey(246)}}"""
        val ask = apply(original, listOf(define) + rows + layout)
        assertEquals(listOf(0, true), ask.overflows[0].let { listOf(it.pageIndex, it.needsPage) })
        // No page-number question on a scan (no text), but the table the new page would cut is asked about.
        assertNull(ask.overflows[0].pageNumber)
        assertEquals(listOf("t-scan" to 1), ask.continuations.map { it.tableId to it.pageIndex })
        val res = apply(original, listOf(define) + rows + layout + """{"type":"setPageFlow","newPages":"copy"}""")
        assertEquals(2, res.pages.size)
        val (p0, p1) = res.pages.map { p -> p.tables.first { it.id == "t-scan" } }
        assertEquals(4 + 6, p0.rows.size + p1.rows.size)
        // Continued rows start at the top of the body (the first ink line of the scan's body).
        close(748.0, p1.bbox.y1, 0)
        val content = String(pageContentBytes(loadPdf(res.bytes).doc.page(1)), Charsets.ISO_8859_1)
        val clips = Regex("""q ([-\d.]+) ([-\d.]+) ([-\d.]+) ([-\d.]+) re W n 1 0 0 1 0 ([-\d.]+) cm /\w+ Do Q""").findAll(content)
            .map { m -> m.groupValues[2].toDouble().let { it to it + m.groupValues[4].toDouble() } }.toList()
        // Paper first, then the continued body under the header, and the header and footer bands at their original places.
        assertTrue(content.take(40), content.startsWith("q ${java.math.BigDecimal(246 / 255.0).round(java.math.MathContext(12)).toPlainString()} g 0 0 595 842 re f Q"))
        assertTrue(clips.toString(), clips.contains(797.0 to 809.0))
        assertTrue(clips.toString(), clips.contains(27.0 to 39.0))
        assertTrue(clips.any { it.second > 740 && it.second < 790 })
    }
}
