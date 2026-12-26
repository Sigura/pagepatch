package com.pagepatch.core.edit

import com.pagepatch.core.Goldens
import com.pagepatch.core.TestFonts
import com.pagepatch.core.fonts.FontFace
import com.pagepatch.core.fonts.FontLookup
import com.pagepatch.core.fonts.FontRequest
import com.pagepatch.core.fonts.FontSource
import com.pagepatch.core.fonts.describeFile
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.PageAnalysis
import com.pagepatch.core.model.TextBox
import com.pagepatch.core.model.toJsonOrNull
import com.pagepatch.core.Rect
import com.pagepatch.core.model.CellSpan
import com.pagepatch.core.model.INK_ASCENT_EM
import com.pagepatch.core.model.Mesh
import com.pagepatch.core.model.MeshVertex
import com.pagepatch.core.model.PathItem
import com.pagepatch.core.model.Segment
import com.pagepatch.core.model.edgeRole
import com.pagepatch.core.model.junctionType
import com.pagepatch.core.model.meshEdges
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.core.model.pageContentBytes
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.PdfHexString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Port of the text-box and table cases of pdf-core/test/edit.test.ts (paging comes with M7); table cases that compare
 * pdf.js renders are left out.
 * The reference reads its output back with pdf.js; here our own analyzer does, one item per text run. Its font
 * set is pdf.js's Liberation fonts, here fonts/: Arimo has Liberation Sans' metrics, so it takes its place.
 */
class EditTest {
    private fun fixture(name: String) = Goldens.fixture(name.removeSuffix(".pdf")).readBytes()
    private fun analyses(bytes: ByteArray): List<PageAnalysis> = analyzeDocument(loadPdf(bytes).doc)
    private fun boxOf(bytes: ByteArray, index: Int, page: Int = 0): TextBox = analyses(bytes)[page].model.textBoxes[index]
    private fun ops(vararg json: String) = json.map { EditOp.parse(Json.parse(it)) }
    private fun apply(bytes: ByteArray, vararg json: String, fonts: FontSource = TestFonts) = applyEdits(bytes, ops(*json), fonts)
    private fun replace(id: String, text: String) = """{"type":"replaceText","elementId":"$id","text":${Json.Str(text).stringify()}}"""

    private fun lines(bytes: ByteArray, page: Int = 0) = analyses(bytes)[page].model.textBoxes.flatMap { it.text.split("\n") }.map { it.trim() }.filter { it.isNotEmpty() }
    /** Lines as pdf.js reads them, invisible (3 Tr) text included, which page models leave out: runs of a baseline joined in content order. */
    private fun allLines(bytes: ByteArray): List<String> {
        val runs = analyses(bytes)[0].interp.runs.filter { it.text.isNotEmpty() }
        val rows = ArrayList<MutableList<com.pagepatch.core.model.RunInternal>>()
        for (r in runs) rows.firstOrNull { abs(it[0].origin[1] - r.origin[1]) < 1 }?.add(r) ?: rows.add(mutableListOf(r))
        return rows.map { row -> row.joinToString("") { it.text }.trim() }
    }
    private fun content(bytes: ByteArray) = String(pageContentBytes(loadPdf(bytes).doc.page(0)), Charsets.ISO_8859_1)

    class Item(val str: String, val x: Double, val y: Double, val w: Double)
    private fun items(bytes: ByteArray) = analyses(bytes)[0].interp.runs.filter { it.text.isNotEmpty() }
        .map { Item(it.text, it.origin[0], it.origin[1], it.end[0] - it.origin[0]) }

    private fun close(expected: Double, actual: Double, digits: Int) =
        assertTrue("expected $expected, got $actual", abs(expected - actual) < Math.pow(10.0, -digits.toDouble()) / 2)

    /** The update section: what was appended after the original bytes. */
    private fun update(original: ByteArray, res: ByteArray) = String(res, original.size, res.size - original.size, Charsets.ISO_8859_1)
    private fun objectNumbers(update: String) = Regex("^(\\d+) 0 obj", RegexOption.MULTILINE).findAll(update).map { it.groupValues[1].toInt() }.toList()

    private fun title(bytes: ByteArray): String? {
        val doc = loadPdf(bytes).doc
        val info = doc.context.lookup(doc.context.trailerInfo.info) as? PdfDict ?: return null
        return when (val t = info.lookup("Title")) { is PdfString -> t.decodeText(); is PdfHexString -> t.decodeText(); else -> null }
    }

    private fun infoNumber(bytes: ByteArray) = (loadPdf(bytes).doc.context.trailerInfo.info as PdfRef).objectNumber

    private fun s1(name: String, index: Int, text: String, gone: String) {
        val original = fixture(name)
        val box = boxOf(original, index)
        val res = apply(original, replace(box.id, text))
        assertEquals(1, res.reports.size)
        assertEquals(box.id, res.reports[0].elementId)
        assertEquals("original", res.reports[0].strategy)
        val out = lines(res.bytes)
        for (l in text.split("\n")) assertTrue("$name: $l in $out", l in out)
        assertFalse(out.joinToString("\n").contains(gone))
        assertEquals(text, res.pages[0].textBoxes[index].text)
    }

    @Test fun s1LatinStandard14() = s1("latin-standard14.pdf", 0, "Annual Report 2026", "Quarterly Report")
    @Test fun s1CyrillicSubset() = s1("cyrillic-subset.pdf", 1, "Привет, редактор!\nСъешь же ещё этих мягких французских булок.", "Это проверка")
    @Test fun s1TurkishSubset() = s1("turkish-subset.pdf", 1, "Şişli'de ılık bir gün.\nİğdır ve Muğla.", "geçirdik")
    @Test fun s1SimpleTrueType() = s1("simple-truetype.pdf", 1, "Edited first line.\nEdited second line, quote op.", "Kerned")

    @Test fun removesTheOldGlyphsFromTheContentStreamAndKeepsAdvances() {
        val original = fixture("simple-truetype.pdf")
        val box = boxOf(original, 1)
        val res = apply(original, replace(box.id, "New text"))
        val c = content(res.bytes)
        for (old in listOf("First line of", "two show", "Second line via", "Kerned", "TJ array")) assertFalse(old, c.contains(old))
        // Tj → [-N] TJ, ' → T* [-N] TJ; the untouched heading and the blue run stay byte-identical.
        assertTrue(Regex("T\\* \\[-\\d+(\\.\\d+)?] TJ").containsMatchIn(c))
        assertTrue(c.contains("(Simple TrueType font, WinAnsi) Tj"))
        assertTrue(c.contains("1 Tc (Spaced blue) Tj"))
        assertEquals(listOf("Simple TrueType font, WinAnsi", "New text", "Spaced blue"), lines(res.bytes))
    }

    @Test fun leavesTheDocumentUnchangedWhenNoFontHasTheGlyph() {
        val original = fixture("cyrillic-subset.pdf")
        val box = boxOf(original, 1)
        val res = apply(original, replace(box.id, "Жёлтый"), fonts = MemoryFonts(emptyList()))
        assertEquals("none", res.reports[0].strategy)
        assertTrue(res.reports[0].warnings[0].contains("Ж"))
        assertArrayEquals(original, res.bytes)
    }

    @Test fun parsesType1CharstringsAndUsesThemForS1Coverage() {
        val original = fixture("type1-cff.pdf")
        val run = analyses(original)[0].boxes[0].runs[0]
        val prog = run.font.program().program!!
        assertEquals("Type1", prog.kind)
        fun box(n: String) = prog.bbox(prog.gidForName(n)!!)!!
        val b = box("B")
        assertEquals(listOf(40.0, 0.0, 600.0, 680.0), listOf(b.x0, b.y0, b.x1, b.y1))
        // seac: Aacute = A plus the acute raised above the cap height.
        assertTrue(box("Aacute").y1 > box("A").y1 + 200)
        val res = apply(original, replace(boxOf(original, 0).id, "aAe Á"))
        assertEquals("original", res.reports.single().strategy)
        assertEquals(5, res.reports[0].glyphs.original)
        assertTrue("aAe Á" in lines(res.bytes))
    }

    @Test fun checksGlyphCoverageInABareCffProgram() {
        val original = fixture("type1-cff.pdf")
        val res = apply(original, replace(boxOf(original, 1).id, "Edited CFF line"))
        assertEquals("original", res.reports.single().strategy)
        assertEquals(15, res.reports[0].glyphs.original)
        assertTrue("Edited CFF line" in lines(res.bytes))
    }

    @Test fun s3DrawsOutlinesCompositionsAndScaledFallbacksWithAnInvisibleTextLayer() {
        val original = fixture("type1-cff.pdf")
        val res = apply(original, replace(boxOf(original, 0).id, "Bé Ж"))
        // B: outline from the Type1 program (no code maps to it); é = e + acute; Ж from Arimo.
        val r = res.reports.single()
        assertEquals("emulated", r.strategy)
        assertEquals("Arimo-Regular", r.substituteFont)
        assertEquals(listOf(2, 1, 1), listOf(r.glyphs.original, r.glyphs.composed, r.glyphs.fallback))
        val c = content(res.bytes)
        assertEquals(4, Regex(" cm [^Q]* f Q").findAll(c).count())
        assertEquals(3, Regex("3 Tr [\\d.]+ Tz [^\\n]* Tj 0 Tr 100 Tz").findAll(c).count())
        assertTrue(allLines(res.bytes).toString(), "Bé Ж" in allLines(res.bytes))
    }

    @Test fun composesSCedillaFromSAndCedillaOfACffFontAtThePositionOfTheGlyph() {
        val original = fixture("type1-cff.pdf")
        val res = apply(original, replace(boxOf(original, 1).id, "Serif ş text"))
        val r = res.reports.single()
        assertEquals("emulated", r.strategy)
        assertEquals(listOf(11, 1, 0), listOf(r.glyphs.original, r.glyphs.composed, r.glyphs.fallback))
        assertTrue(allLines(res.bytes).toString(), "Serif ş text" in allLines(res.bytes))
        // "Serif " keeps its original glyph positions; ş starts where the original "t" did.
        val before = items(original)
        val after = items(res.bytes)
        fun at(items: List<Item>, s: String) = items.first { it.str.startsWith(s) }
        close(at(before, "Serif").x, at(after, "Serif").x, 3)
        val serifSpace = (556 + 444 + 333 + 278 + 333 + 250) / 1000.0 * 16 // Times AFM widths at 16 pt
        close(at(before, "Serif").x + serifSpace, at(after, "ş").x, 2)
    }

    @Test fun picksAFallbackFaceFromTheIndexedCoverageAndLoadsOnlyThatFace() {
        val lookup = FontLookup(TestFonts)
        val req = FontRequest("Unknown-Font", bold = false, italic = false, serif = false, mono = false)
        assertTrue(lookup.faces.size > 1)
        assertNull(lookup.findFallback(req, "漢字"))
        assertEquals(0, lookup.loadedFaceCount)
        val face = lookup.findFallback(req, "Ж")
        assertTrue(face!!.font.hasGlyphForCodePoint('Ж'.code))
        assertFalse(face.face.serif)
        assertEquals(1, lookup.loadedFaceCount)
    }

    @Test fun s2EmbedsAMetricCompatibleSubsetAndLeavesMetadataAlone() {
        val original = fixture("latin-standard14.pdf")
        val box = boxOf(original, 0)
        val res = apply(original, replace(box.id, "Quarterly Raporu ş"))
        val r = res.reports.single()
        assertEquals(listOf("substitute", "Helvetica-Bold", "Arimo-Bold"), listOf(r.strategy, r.fontName, r.substituteFont))
        assertTrue("Quarterly Raporu ş" in lines(res.bytes))
        val doc = loadPdf(res.bytes).doc
        val fonts = (doc.page(0).node.lookup("Resources") as PdfDict).lookup("Font") as PdfDict
        val tk = fonts.lookup("TK1") as PdfDict
        assertEquals("/Type0", tk.get("Subtype").toString())
        assertEquals("/Identity-H", tk.get("Encoding").toString())
        assertTrue(tk.get("ToUnicode") is PdfRef)
        assertTrue(tk.get("BaseFont").toString(), Regex("^/[A-Z]{6}\\+Arimo-Bold$").matches(tk.get("BaseFont").toString()))
        // Same size and start position as the original line; /Info is not rewritten.
        val b0 = items(original)[0]
        val a0 = items(res.bytes)[0]
        assertEquals(listOf(b0.x, b0.y), listOf(a0.x, a0.y))
        assertFalse(infoNumber(original) in objectNumbers(update(original, res.bytes)))
        assertEquals("latin-standard14", title(res.bytes))
    }

    @Test fun embedsAFaceFromACollectionAndNeverARestrictedLicenceFont() {
        fun font(name: String) = File(Goldens.root, "fonts/arimo/$name").readBytes()
        val restricted = font("Arimo_700Bold.ttf")
        val os2 = tables(restricted).getValue("OS/2")
        restricted[os2 + 8] = 0
        restricted[os2 + 9] = 2
        val pair = ttc(listOf(font("Arimo_400Regular.ttf"), font("Arimo_700Bold.ttf")))
        val both = MemoryFonts(listOf(Triple("a/restricted.ttf", restricted, "local"), Triple("b/pair.ttc", pair, "bundled")))
        data class F(val ps: String, val face: Int?, val source: String, val embeddable: Boolean, val free: Boolean)
        assertEquals(
            listOf(F("Arimo-Bold", null, "local", false, true), F("Arimo-Regular", 0, "bundled", true, true), F("Arimo-Bold", 1, "bundled", true, true)),
            both.list().map { F(it.postscriptName, it.face, it.source, it.embeddable, it.license.free) },
        )
        val original = fixture("latin-standard14.pdf")
        val box = boxOf(original, 0)
        val res = apply(original, replace(box.id, "Quarterly Raporu ş"), fonts = both)
        assertEquals("substitute", res.reports.single().strategy)
        assertEquals("Arimo-Bold", res.reports[0].substituteFont)
        assertTrue("Quarterly Raporu ş" in lines(res.bytes))
        val alone = apply(original, replace(box.id, "Quarterly Raporu ş"), fonts = MemoryFonts(listOf(Triple("a/restricted.ttf", restricted, "local"))))
        assertNotEquals("substitute", alone.reports[0].strategy)
    }

    @Test fun incrementalSaveKeepsTheOriginalBytesAsAPrefixAndAppendsOnlyChangedObjects() {
        val original = fixture("latin-standard14.pdf")
        val box = boxOf(original, 0)
        val res = apply(original, replace(box.id, "Annual Report"))
        assertTrue(res.bytes.size > original.size)
        assertArrayEquals(original, res.bytes.copyOf(original.size))
        val u = update(original, res.bytes)
        val objs = objectNumbers(u)
        // The page dict (new /Contents) and the new content stream; no metadata, fonts or other pages.
        assertEquals(2, objs.size)
        assertFalse(infoNumber(original) in objs)
        assertTrue(Regex("trailer\\n<<[^>]*/Prev \\d+").containsMatchIn(u))
        assertEquals("latin-standard14", title(res.bytes))
    }

    @Test fun movesABoxByExactlyDxDy() {
        val original = fixture("latin-standard14.pdf")
        val box = boxOf(original, 1)
        val res = apply(original, """{"type":"moveElement","elementId":"${box.id}","dx":25.5,"dy":-40}""")
        assertEquals(box.id, res.reports.single().elementId)
        assertEquals("original", res.reports[0].strategy)
        val before = items(original)
        val after = items(res.bytes)
        for (l in box.text.split("\n")) {
            val b = before.first { it.str == l }
            val a = after.first { it.str == l }
            close(b.x + 25.5, a.x, 3)
            close(b.y - 40, a.y, 3)
        }
        // Other text stays where it was.
        val qb = before.first { it.str == "Quarterly Report" }
        val qa = after.first { it.str == "Quarterly Report" }
        assertEquals(listOf(qb.x, qb.y, qb.w), listOf(qa.x, qa.y, qa.w))
        close(box.bbox.x0 + 25.5, res.pages[0].textBoxes[1].bbox.x0, 1)
    }

    @Test fun addsTextInAFontThePageAlreadyUsesOrASubstitute() {
        val original = fixture("latin-standard14.pdf")
        val res = apply(
            original,
            """{"type":"addTextBox","id":"a1","pageIndex":0,"bbox":{"x0":100,"y0":300,"x1":400,"y1":340},"text":"Own font text","fontSize":12,"fontFamily":"Helvetica"}""",
            """{"type":"addTextBox","id":"a2","pageIndex":0,"bbox":{"x0":100,"y0":200,"x1":400,"y1":240},"text":"Привет","fontSize":12,"fontFamily":"Helvetica"}""",
        )
        assertEquals(listOf("a1", "a2"), res.reports.map { it.elementId })
        assertEquals(listOf("original", "substitute"), res.reports.map { it.strategy })
        assertEquals(13, res.reports[0].glyphs.original)
        assertEquals("Arimo-Regular", res.reports[1].substituteFont)
        val items = items(res.bytes)
        val own = items.first { it.str == "Own font text" }
        close(100.0, own.x, 3)
        close(340 - 0.718 * 12, own.y, 1) // Helvetica ascender 718
        assertTrue(items.any { it.str == "Привет" })
        assertTrue(res.pages[0].textBoxes.map { it.id }.containsAll(listOf("a1", "a2")))
        assertArrayEquals(original, res.bytes.copyOf(original.size))
    }

    @Test fun recoloursRightAlignsAndReSpacesABoxAndCentresAnAddedBox() {
        val original = fixture("latin-standard14.pdf")
        val box = boxOf(original, 1)
        val r0 = box.runs[0]
        val size = r0.fontSize * hypot(r0.matrix[2], r0.matrix[3])
        val res = apply(
            original,
            """{"type":"setTextStyle","elementId":"${box.id}","color":{"space":"rgb","values":[1,0,0]},"align":"right","lineSpacing":2}""",
            """{"type":"addTextBox","id":"c1","pageIndex":0,"bbox":{"x0":100,"y0":150,"x1":400,"y1":190},"text":"Centred","fontSize":12,"fontFamily":"Helvetica"}""",
            """{"type":"setTextStyle","elementId":"c1","align":"center"}""",
        )
        assertEquals(listOf(box.id, "c1"), res.reports.map { it.elementId })
        assertEquals(listOf("original", "original"), res.reports.map { it.strategy })
        val before = items(original)
        val after = items(res.bytes)
        val lines = box.text.split("\n")
        assertTrue(lines.size > 1)
        val right = lines.maxOf { l -> before.first { it.str == l }.let { it.x + it.w } }
        val top = before.first { it.str == lines[0] }.y
        lines.forEachIndexed { k, l ->
            val a = after.first { it.str == l }
            close(right, a.x + a.w, 1)
            close(top - k * 2 * size, a.y, 3)
        }
        assertTrue(content(res.bytes).contains("1 0 0 rg"))
        val styled = res.pages[0].textBoxes[1]
        assertEquals(listOf("right", box.text), listOf(styled.align, styled.text))
        close(2 * size, styled.lineHeight, 9)
        val c = after.first { it.str == "Centred" }
        close(250.0, c.x + c.w / 2, 1)
    }

    @Test fun listsFilledShapesAndPaintsAFillUnderMovedAndAddedTextOnlyWhenAsked() {
        val original = fixture("table.pdf")
        val model = analyses(original)[0].model
        val header = model.tables[0].cells[0]
        val behind = model.backgrounds.filter {
            it.bbox.x0 <= header.bbox.x0 + 1 && it.bbox.x1 >= header.bbox.x1 - 1 && it.bbox.y0 <= header.bbox.y0 + 1 && it.bbox.y1 >= header.bbox.y1 - 1
        }
        assertEquals(header.fill?.values, behind.last().color?.values)
        assertEquals(header.fill?.space, behind.last().color?.space)

        val box = model.textBoxes[0]
        val grey = """{"space":"gray","values":[0.8]}"""
        val res = apply(
            original,
            """{"type":"moveElement","elementId":"${box.id}","dx":10,"dy":-20,"background":$grey}""",
            """{"type":"addTextBox","id":"n1","pageIndex":0,"bbox":{"x0":100,"y0":100,"x1":300,"y1":130},"text":"New","fontSize":12,"fontFamily":"Helvetica","background":{"space":"rgb","values":[1,1,0]}}""",
            """{"type":"addTextBox","id":"n2","pageIndex":0,"bbox":{"x0":100,"y0":50,"x1":300,"y1":80},"text":"Plain","fontSize":12,"fontFamily":"Helvetica","background":null}""",
        )
        val c = content(res.bytes)
        val moved = res.pages[0].textBoxes.first { it.id == box.id }.bbox
        // The fill is drawn in the moved coordinate system, so its rect is the box before the move (plus padding).
        val fill = Regex("q 0\\.8 g ([-\\d.]+) ([-\\d.]+) ([-\\d.]+) ([-\\d.]+) re f Q\\n").find(c)
        assertNotNull(fill)
        val (x, y, w, h) = fill!!.groupValues.drop(1).map { it.toDouble() }
        close(moved.x0 - 1, x + 10, 1)
        close(moved.y1 + 1, y - 20 + h, 1)
        close(moved.x1 - moved.x0 + 2, w, 1)
        assertTrue(c.indexOf("0.8 g") < c.indexOf("BT", c.indexOf("0.8 g")))
        // Moved with a fill, the text is drawn after the header fill painted later in the original stream, not hidden under it.
        assertTrue(c.indexOf("0.8 g") > c.indexOf("0.85 0.9 0.97 rg"))
        assertTrue(Regex("q 1 1 0 rg 99 [-\\d.]+ 202 [-\\d.]+ re f Q\\nq BT").containsMatchIn(c))
        assertEquals(2, Regex("re f Q").findAll(c).count())

        val off = apply(
            original,
            """{"type":"moveElement","elementId":"${box.id}","dx":10,"dy":-20}""",
            """{"type":"setTextStyle","elementId":"${box.id}","background":$grey}""",
            """{"type":"moveElement","elementId":"${box.id}","dx":5,"dy":0}""",
            """{"type":"setTextStyle","elementId":"${box.id}","background":null}""",
        )
        assertFalse(content(off.bytes).contains("0.8 g"))
    }

    @Test fun theSecondEditOnTheLargeFileAnalysesOnlyItsPage() {
        val original = fixture("merged-300.pdf")
        val session = EditSession(original, TestFonts)
        val pageCount = loadPdf(original).doc.pages().size
        val page = 290
        val boxes = analyses(original)[page].model.textBoxes
        val first = listOf(replace(boxes[0].id, "First edit"))
        val second = first + """{"type":"moveElement","elementId":"${boxes[0].id}","dx":10,"dy":-5}"""
        var t = System.nanoTime()
        session.apply(ops(*first.toTypedArray()))
        val firstMs = (System.nanoTime() - t) / 1_000_000
        assertEquals(pageCount, session.analysedPages)
        t = System.nanoTime()
        val res = session.apply(ops(*second.toTypedArray()))
        val secondMs = (System.nanoTime() - t) / 1_000_000
        assertEquals(pageCount + 1, session.analysedPages)
        println("merged-300: first apply $firstMs ms ($pageCount pages analysed), second apply $secondMs ms (1 page)")
        // The cached result is the one a full analysis gives.
        val full = applyEdits(original, ops(*second.toTypedArray()), TestFonts)
        assertArrayEquals(full.bytes, res.bytes)
        assertEquals(full.toJson("merged-300.pdf", Json.Arr(emptyList())).stringify(), res.toJson("merged-300.pdf", Json.Arr(emptyList())).stringify())
    }

    // ---- tables (edit.test.ts "tables" … "scanned tables"; cases that need pdf.js renders are left out) ----

    private fun defineGrid(tableId: String, ys: List<Number>, xs: List<Number>, snapped: Boolean = false, extra: String = "") =
        """{"type":"defineTable","tableId":"$tableId","pageIndex":0,"vertices":[${ys.joinToString(",") { y -> "[" + xs.joinToString(",") { x -> """{"x":$x,"y":$y,"snapped":$snapped}""" } + "]" }}],"spans":[],"borderWidth":0,"headerRows":0,"origin":"vector"$extra}"""

    data class Pos(val str: String, val x: Double, val y: Double, val w: Double, val size: Double)
    private fun positions(bytes: ByteArray) = analyses(bytes)[0].interp.runs.filter { it.text.isNotEmpty() }
        .map { Pos(it.text, it.origin[0], it.origin[1], it.end[0] - it.origin[0], it.userSize) }
    private fun List<Pos>.at(s: String) = first { it.str == s }

    @Test fun detectsTheBorderedGridCellTextAndHeaderFill() {
        val m = analyses(fixture("table.pdf"))[0].model
        assertEquals(1, m.tables.size)
        val t = m.tables[0]
        assertEquals(listOf(4, 4, true, 1.0), listOf(t.rows.size, t.cols.size, t.bordered, t.confidence))
        assertEquals(
            listOf("Item", "Qty", "Price", "Total", "Apples", "10", "1.20", "12.00", "Pears", "4", "2.50", "10.00", "Cherries", "200", "0.10", "20.00"),
            t.cells.map { it.text },
        )
        assertEquals(listOf(0, 0, 0, 0), t.cells.filter { it.fill != null }.map { it.row })
        assertEquals(listOf("Inventory", "Text below the table moves when rows are added or removed."), m.textBoxes.map { it.text.split("\n")[0] })
    }

    @Test fun insertsARowUntouchedCellsStayRowsBelowShiftByOneRow() {
        val original = fixture("table.pdf")
        val t = analyses(original)[0].model.tables[0]
        val res = apply(
            original,
            """{"type":"tableInsertRow","tableId":"${t.id}","index":1,"position":"below"}""",
            """{"type":"setCellText","tableId":"${t.id}","row":2,"col":0,"text":"Bananas"}""",
            """{"type":"setCellText","tableId":"${t.id}","row":1,"col":3,"text":"12.50"}""",
        )
        assertTrue(res.reports.all { it.strategy == "original" })
        val before = positions(original)
        val after = positions(res.bytes)
        for (s in listOf("Item", "Total", "Apples", "1.20")) assertEquals(before.at(s), after.at(s))
        for (s in listOf("Pears", "20.00", "Text below the table moves when rows are added or removed.")) {
            close(before.at(s).x, after.at(s).x, 3)
            close(before.at(s).y - 24, after.at(s).y, 3)
        }
        close(before.at("Apples").x, after.at("Bananas").x, 3)
        close(before.at("Apples").y - 24, after.at("Bananas").y, 3)
        assertEquals(before.at("12.00").copy(str = "12.50"), after.at("12.50"))
        assertFalse(after.any { it.str == "12.00" })
        val nt = res.pages[0].tables[0]
        assertEquals(5, nt.rows.size)
        close(t.bbox.y0 - 24, nt.bbox.y0, 3)
        // The old ruling lines are no longer painted; the regenerated grid has 6 horizontal and 5 vertical lines.
        assertEquals(11, Regex(" m [\\d.]+ [\\d.]+ l S").findAll(content(res.bytes)).count())
    }

    @Test fun deletesAColumnAndDefinesABorderlessTable() {
        val original = fixture("table.pdf")
        val t = analyses(original)[0].model.tables[0]
        val res = apply(original, """{"type":"tableDeleteCol","tableId":"${t.id}","index":1}""")
        val after = positions(res.bytes).map { it.str }
        assertFalse("Qty" in after)
        assertFalse("200" in after)
        assertEquals(listOf("Item", "Price", "Total"), res.pages[0].tables[0].cells.take(3).map { it.text })

        val grid = apply(
            original,
            defineGrid("g1", listOf(615, 595, 575), listOf(55, 420)),
            """{"type":"setCellText","tableId":"g1","row":1,"col":0,"text":"Second line, edited."}""",
        )
        val g = grid.pages[0].tables.first { it.id == "g1" }
        assertFalse(g.bordered)
        assertEquals(listOf("Text below the table moves when rows are added or removed.", "Second line, edited."), g.cells.map { it.text })
        assertEquals(listOf("Inventory"), grid.pages[0].textBoxes.map { it.text })
        assertTrue("Second line, edited." in allLines(grid.bytes))

        // A table under a growing table moves down with it.
        val both = apply(
            original,
            defineGrid("g1", listOf(615, 595, 575), listOf(55, 420)),
            """{"type":"tableInsertRow","tableId":"${t.id}","index":0,"position":"below"}""",
        )
        close(585.0 - 24, positions(both.bytes).at("A second line under the table.").y, 3)
        close(615.0 - 24, both.pages[0].tables.first { it.id == "g1" }.bbox.y1, 3)
    }

    private fun gridOf(t: com.pagepatch.core.model.Table) =
        Pair(listOf(t.rows[0].y1) + t.rows.map { it.y0 }, listOf(t.cols[0].x0) + t.cols.map { it.x1 })
    private fun spansOf(t: com.pagepatch.core.model.Table) =
        t.cells.filter { it.rowSpan != null || it.colSpan != null }.map { CellSpan(it.row, it.col, it.rowSpan ?: 1, it.colSpan ?: 1) }
    private fun spansJson(spans: List<CellSpan>) = Json.Arr(spans.map { it.toJson() }).stringify()
    /** The Table tool's Confirm with the detected defaults: header row 1, band as wide as the thickest border. */
    private fun defineDetected(t: com.pagepatch.core.model.Table): String {
        val (ys, xs) = gridOf(t)
        val v = ys.joinToString(",") { y -> "[" + xs.joinToString(",") { x -> """{"x":${Json.Num(x).stringify()},"y":${Json.Num(y).stringify()},"snapped":true}""" } + "]" }
        return """{"type":"defineTable","tableId":"${t.id}","pageIndex":0,"vertices":[$v],"spans":${spansJson(spansOf(t))},"borderWidth":1.6,"headerRows":1,"origin":"vector"}"""
    }
    private fun meshOf(t: com.pagepatch.core.model.Table): Mesh {
        val (ys, xs) = gridOf(t)
        return Mesh(ys.map { y -> xs.map { x -> MeshVertex(x, y, true) } }, spansOf(t))
    }

    @Test fun zebraRowsAddedAndRemovedKeepEveryJunctionAndEdgePiece() {
        val original = fixture("zebra-table.pdf")
        val a0 = analyses(original)[0]
        val t0 = a0.model.tables[0]
        assertEquals(listOf(CellSpan(4, 0, 1, 3)), spansOf(t0))
        assertEquals(2, t0.pattern!!.zebra!!.size)
        val res = apply(
            original,
            defineDetected(t0),
            """{"type":"tableInsertRow","tableId":"${t0.id}","index":3,"position":"below"}""",
            """{"type":"tableInsertRow","tableId":"${t0.id}","index":1,"position":"above"}""",
            """{"type":"tableDeleteRow","tableId":"${t0.id}","index":2}""",
        )
        val a1 = analyses(res.bytes)[0]
        val t1 = a1.model.tables[0]
        assertEquals(6, t1.rows.size)
        assertEquals(listOf(CellSpan(5, 0, 1, 3)), spansOf(res.pages[0].tables[0]))
        assertEquals(listOf("Total", "42.00"), res.pages[0].tables[0].cells.filter { it.row == 5 && it.covered != true }.map { it.text })
        // The re-detected table proposes the same merge, from the drawn borders alone.
        assertEquals(listOf(CellSpan(5, 0, 1, 3)), spansOf(t1))

        val scale = 8.0
        fun strokes(a: PageAnalysis, x: Double, y: Double, rx: Double, ry: Double) =
            rasterize(a.tables[0].paths, Rect(x - rx, y - ry, x + rx, y + ry), scale, "stroke")
        class Junction(val type: String?, val key: String, val p: MeshVertex)
        class Edge(val role: String, val dir: Char, val x: Double, val y: Double)
        fun pieces(t: com.pagepatch.core.model.Table): Pair<List<Junction>, List<Edge>> {
            val m = meshOf(t)
            val (ys, xs) = gridOf(t)
            // A junction piece is its type plus the roles of the lines meeting there (a tee on the header separator looks different from one on a body row).
            val junctions = m.vertices.flatMapIndexed { r, row ->
                row.mapIndexed { c, p -> Junction(junctionType(m, r, c), "${junctionType(m, r, c)}/${edgeRole('h', r, ys.size - 1, 1)}/${edgeRole('v', c, xs.size - 1, 1)}", p) }
            }
            val edges = meshEdges(m).map { e ->
                Edge(edgeRole(e.dir, if (e.dir == 'h') e.row else e.col, if (e.dir == 'h') ys.size - 1 else xs.size - 1, 1), e.dir, (e.a.x + e.b.x) / 2, (e.a.y + e.b.y) / 2)
            }
            return junctions to edges
        }
        val (j0, e0) = pieces(t0)
        val (j1, e1) = pieces(t1)
        assertEquals(9, j0.mapNotNull { it.type }.filter { it.isNotEmpty() }.toSet().size)
        for (j in j1) {
            if (j.type.isNullOrEmpty()) continue
            val ref = j0.firstOrNull { it.key == j.key }
            assertNotNull(j.key, ref)
            assertEquals("${j.key} at ${j.p.x},${j.p.y}", 0.0, rasterDiff(strokes(a1, j.p.x, j.p.y, 5.0, 5.0), strokes(a0, ref!!.p.x, ref.p.y, 5.0, 5.0)), 0.0)
        }
        for (e in e1) {
            val ref = e0.first { it.role == e.role }
            val (rx, ry) = if (e.dir == 'h') 4.0 to 5.0 else 5.0 to 4.0
            assertEquals("${e.role} at ${e.x},${e.y}", 0.0, rasterDiff(strokes(a1, e.x, e.y, rx, ry), strokes(a0, ref.x, ref.y, rx, ry)), 0.0)
        }
        // Row fills as drawn, sampled inside the first column: header, zebra (none, grey, none, grey), Total.
        val (ys, xs) = gridOf(t1)
        fun fillAt(r: Int): String {
            val y = (ys[r] + ys[r + 1]) / 2
            return rasterize(a1.tables[0].paths, Rect(xs[0] + 10, y, xs[0] + 11, y + 1), 1.0, "fill")[0][0]
        }
        assertEquals(listOf("0.85,0.90,0.97", "", "0.93,0.93,0.93", "", "0.93,0.93,0.93", "1.00,0.96,0.85"), (0 until ys.size - 1).map { fillAt(it) })
    }

    @Test fun savedTableComesBackFromPieceInfoAndFurtherEditsKeepThePattern() {
        val original = fixture("zebra-table.pdf")
        val t0 = analyses(original)[0].model.tables[0]
        assertNull(t0.setup)
        val res = apply(original, defineDetected(t0), """{"type":"tableInsertRow","tableId":"${t0.id}","index":3,"position":"below"}""")
        val saved = res.pages[0].tables[0]
        val reopened = analyses(res.bytes)[0].model.tables[0]
        assertNotNull(reopened.setup)
        assertEquals(saved.setup!!.spans, reopened.setup!!.spans)
        assertEquals(1, reopened.setup!!.headerRows)
        reopened.setup!!.vertices.forEachIndexed { r, row ->
            row.forEachIndexed { c, p ->
                assertTrue(abs(p.x - saved.setup!!.vertices[r][c].x) <= 1)
                assertTrue(abs(p.y - saved.setup!!.vertices[r][c].y) <= 1)
            }
        }
        assertEquals(saved.pattern!!.toJson().stringify(), reopened.pattern!!.toJson().stringify())
        // One more row on the reopened file: the zebra sequence goes on, the Total row stays merged.
        val again = apply(res.bytes, """{"type":"tableInsertRow","tableId":"${reopened.id}","index":4,"position":"below"}""")
        val t2 = again.pages[0].tables[0]
        assertEquals(listOf(CellSpan(6, 0, 1, 3)), spansOf(t2))
        assertEquals(listOf(0.85, null, 0.93, null, 0.93, null, 1.0), t2.cells.filter { it.col == 0 }.map { it.fill?.values?.get(0) })
        assertEquals(8, analyses(again.bytes)[0].model.tables[0].setup!!.vertices.size)
    }

    private fun heights(t: com.pagepatch.core.model.Table) = t.rows.map { Math.round((it.y1 - it.y0) * 100) / 100.0 }
    private fun rule(a: PageAnalysis) = a.interp.paths.first { p ->
        p.segments.any { s -> abs(s.x1 - s.x0 - 480) < 0.01 && abs(s.y0 - s.y1) < 0.01 } && p.paint != "none" && p !in a.tables[0].paths
    }

    @Test fun longCellValueWrapsInTheCellAndTheRowGrows() {
        val original = fixture("image-table.pdf")
        val a0 = analyses(original)[0]
        val t0 = a0.model.tables[0]
        assertEquals(listOf(24.0, 50.0, 50.0, 50.0), heights(t0))
        val long = "Fresh from the orchard, picked this morning and packed in recyclable crates for delivery"
        val res = apply(original, """{"type":"setCellText","tableId":"${t0.id}","row":1,"col":2,"text":"$long"}""")
        assertTrue(res.reports.all { it.strategy == "original" })
        assertTrue(res.overflows.isEmpty())
        val t1 = res.pages[0].tables[0]
        val grow = t1.rows[1].y1 - t1.rows[1].y0 - 50
        assertTrue(grow > 20)
        assertEquals(listOf(24.0, 50.0, 50.0), heights(t1).filterIndexed { i, _ -> i != 1 })
        val delta = t1.bbox.y0 - t0.bbox.y0
        close(-grow, delta, 3)

        val before = positions(original)
        val after = positions(res.bytes)
        val lines = after.filter { long.contains(it.str.trim()) && it.str.trim().length > 1 }
        assertTrue(lines.size >= 3)
        assertEquals(long, lines.joinToString(" ") { it.str.trim() })
        for (l in lines) {
            close(11.0, l.size, 3)
            close(before.at("Fresh").x, l.x, 3)
            assertTrue(l.x + l.w <= 540 - 5)
        }
        for (s in listOf("Item", "Picture", "Notes")) assertEquals(before.at(s), after.at(s))
        // Middle-aligned neighbours stay centred in the taller row; rows below and content under the table move by delta.
        close(before.at("Apples").y - grow / 2, after.at("Apples").y, 3)
        for (s in listOf("Pears", "Sweet", "Text below the table moves with it.")) {
            close(before.at(s).x, after.at(s).x, 3)
            close(before.at(s).y + delta, after.at(s).y, 3)
        }
        val a1 = analyses(res.bytes)[0]
        assertEquals(2, a1.interp.images.size)
        a0.interp.images.forEachIndexed { i, im ->
            val moved = a1.interp.images[i]
            assertEquals(im.ctm.take(4), moved.ctm.take(4))
            close(im.bbox.x0, moved.bbox.x0, 3)
            close(im.bbox.y0 + delta, moved.bbox.y0, 3)
        }
        close(rule(a0).segments[0].y0 + delta, rule(a1).segments[0].y0, 3)
    }

    private fun rejects(pattern: String, block: () -> Unit) {
        val e = runCatching(block).exceptionOrNull()
        assertNotNull("expected an error matching $pattern", e)
        assertTrue("${e!!.message} !~ $pattern", Regex(pattern).containsMatchIn(e.message.orEmpty()))
    }

    @Test fun imageCellMovesByTranslationOnlyAndACellSmallerThanItsImageIsRejected() {
        val original = fixture("image-table.pdf")
        val a0 = analyses(original)[0]
        val t0 = a0.model.tables[0]
        val m0 = t0.cells.first { it.row == 2 && it.col == 1 }.minSize!!
        assertEquals(listOf(44.0, 34.0), listOf(m0.width, m0.height))
        val res = apply(
            original,
            """{"type":"tableInsertRow","tableId":"${t0.id}","index":1,"position":"below"}""",
            """{"type":"tableInsertRow","tableId":"${t0.id}","index":0,"position":"below"}""",
        )
        val a1 = analyses(res.bytes)[0]
        val pic0 = a0.interp.images[0]
        val pic1 = a1.interp.images[0]
        // Same image XObject, same scale: only the translation part of its matrix changed.
        assertEquals(pic0.ctm.take(4), pic1.ctm.take(4))
        close(pic0.ctm[4], pic1.ctm[4], 6)
        close(pic0.ctm[5] - 100, pic1.ctm[5], 6)
        val cell = res.pages[0].tables[0].cells.first { it.row == 4 && it.col == 1 }
        assertEquals(1, cell.images!!.size)
        val im = cell.images!![0]
        for ((a, b) in listOf(im.x0 to pic1.bbox.x0, im.y0 to pic1.bbox.y0, im.x1 to pic1.bbox.x1, im.y1 to pic1.bbox.y1)) close(b, a, 6)
        assertEquals(listOf(44.0, 34.0), listOf(cell.minSize!!.width, cell.minSize!!.height))

        rejects("can't be smaller than 44\\.0 × 34\\.0 pt") { apply(original, """{"type":"resizeTable","tableId":"${t0.id}","rowHeights":[24,50,30,50]}""") }
        apply(original, """{"type":"resizeTable","tableId":"${t0.id}","rowHeights":[24,50,34,50]}""")
    }

    @Test fun aColumnThatDoesNotFitIsRejectedUnlessShrink() {
        val original = fixture("image-table.pdf")
        val t0 = analyses(original)[0].model.tables[0]
        val insert = """"type":"tableInsertCol","tableId":"${t0.id}","index":2,"position":"right""""
        rejects("exceed the page width by 105\\.0 pt") { apply(original, "{$insert}") }
        val res = apply(original, """{$insert,"fit":"shrink"}""")
        val t1 = res.pages[0].tables[0]
        assertEquals(60.0, t1.bbox.x0, 0.0)
        close(540.0, t1.bbox.x1, 6)
        assertEquals(listOf(93.33, 120.0, 106.67, 160.0), t1.cols.map { Math.round((it.x1 - it.x0) * 100) / 100.0 })
        val after = positions(res.bytes)
        val inTable = after.filter { it.str.trim().isNotEmpty() && it.y > t1.bbox.y0 && it.y < t1.bbox.y1 }
        assertTrue(inTable.size >= 9)
        for (i in inTable) close(11.0, i.size, 3)
        // Centred header text stays centred in its narrower column.
        val pic = after.at("Picture")
        close((t1.cols[1].x0 + t1.cols[1].x1) / 2, pic.x + pic.w / 2, 1)
        val img = analyses(res.bytes)[0].interp.images[0]
        close((t1.cols[1].x0 + t1.cols[1].x1) / 2, (img.bbox.x0 + img.bbox.x1) / 2, 6)
    }

    private val scanXs = listOf(60, 200, 330, 450, 540)
    private val scanYs = listOf(700, 670, 644, 618, 592, 566)
    private fun grey(v: Int) = """{"space":"gray","values":[${Json.Num(v / 255.0).stringify()}]}"""
    private fun fillsJson(fill: (Int, Int) -> String?) =
        "[" + (0 until 5).joinToString(",") { r -> "[" + (0 until 4).joinToString(",") { c -> fill(r, c) ?: "null" } + "]" } + "]"
    private fun inkJson(box: (Int, Int) -> List<Number>?) =
        "[" + (0 until 5).joinToString(",") { r ->
            "[" + (0 until 4).joinToString(",") { c ->
                box(r, c)?.let { (x0, x1, y0, y1, line, ascent) -> """{"x0":$x0,"x1":$x1,"y0":$y0,"y1":$y1,"line":$line,"ascent":$ascent}""" } ?: "null"
            } + "]"
        } + "]"
    private operator fun <T> List<T>.component6() = this[5]
    /** The scanned table's defineTable, with `raster` extras (fills, inkBoxes) as JSON. */
    private fun defineScan(fills: String = fillsJson { r, _ -> if (r == 0) grey(212) else null }, more: String = "") =
        defineGrid("t-scan", scanYs, scanXs, snapped = true).replace(""""borderWidth":0,"headerRows":0,"origin":"vector"""", """"borderWidth":1.5,"headerRows":1,"origin":"raster","raster":{"paper":${grey(248)},"ink":${grey(50)},"fills":$fills$more}""")

    @Test fun scanFillsFollowTheirCellsIntoTheNewGrid() {
        val fills = fillsJson { r, c -> if (r == 0) grey(212) else if (r == 2 && c == 1) grey(180) else null }
        val res = apply(
            fixture("scanned-table.pdf"),
            defineScan(fills),
            """{"type":"tableInsertRow","tableId":"t-scan","index":1,"position":"above"}""",
            """{"type":"setCellText","tableId":"t-scan","row":4,"col":2,"text":"x","background":${grey(100)}}""",
        )
        val moved = res.pages[0].tables[0].setup!!.raster!!.fills!!.map { row -> Json.Arr(row.map { it.toJsonOrNull() }).stringify() }
        val f = (Json.parse(fills) as Json.Arr).items.map { it.stringify() }
        assertEquals(6, moved.size)
        assertEquals(f[0], moved[0])
        // The inserted row takes the nearest body cell of each column, the original row 1.
        assertEquals(f[1], moved[1])
        assertEquals(f[1], moved[2])
        assertEquals(f[2], moved[3])
        assertEquals(Json.parse("[null,null,${grey(100)},null]").stringify(), moved[4])
        assertEquals(f[4], moved[5])
    }

    @Test fun textInAnEmptyInsertedCellWrapsAtTheInkSizeAndItsRowGrows() {
        val original = fixture("scanned-table.pdf")
        val inkBoxes = inkJson { r, c -> listOf(scanXs[c] + 4, scanXs[c] + 60, scanYs[r + 1] + 8, scanYs[r + 1] + 16, 8, 6.6) }
        // Lines without descenders: the ascent gives the larger estimate (the full line only 8 / 0.95).
        val size = 6.6 / INK_ASCENT_EM
        val long = "A much longer value than the column is wide, so it has to wrap over several lines"
        val res = apply(
            original,
            defineScan(more = ""","inkBoxes":$inkBoxes"""),
            """{"type":"tableInsertRow","tableId":"t-scan","index":1,"position":"above"}""",
            """{"type":"setCellText","tableId":"t-scan","row":1,"col":1,"text":"$long"}""",
        )
        assertNotEquals("none", res.reports.first { it.elementId == "t-scan:1,1" }.strategy)
        val t = res.pages[0].tables[0]
        val hs = t.rows.map { it.y1 - it.y0 }
        // At least three wrapped lines at 1.2 × the estimated size: more than the original 26 pt.
        assertTrue(hs[1] > 3 * 1.2 * size)
        assertEquals(listOf(30.0, 26.0, 26.0, 26.0, 26.0), hs.filterIndexed { i, _ -> i != 1 })
        // The model's ink boxes follow their cells into the new grid (the editor's size estimate and a reopened file read them by row).
        val moved = t.setup!!.raster!!.inkBoxes!!
        assertEquals(6, moved.size)
        assertEquals(
            (0 until 4).map { c -> listOf(scanXs[c] + 4.0, scanYs[1] + 8.0, scanXs[c] + 60.0, scanYs[1] + 16.0, 8.0, 6.6) },
            moved[0].map { b -> listOf(b!!.x0, b.y0, b.x1, b.y1, b.line, b.ascent) },
        )
        assertTrue(moved[1].all { it == null })
        close(scanYs[2] + 16.0 - scanYs[1], moved[2][0]!!.y1 - t.rows[2].y1, 6)
        close(scanYs[5] + 8.0 - scanYs[5], moved[5][3]!!.y0 - t.rows[5].y0, 6)
        val row = t.rows[1]
        val items = positions(res.bytes).filter { long.contains(it.str.trim()) && it.str.trim().length > 1 }
        assertTrue(items.size >= 3)
        assertEquals(long, items.joinToString(" ") { it.str.trim() })
        for (i in items) {
            close(size, i.size, 3)
            assertTrue(i.x >= scanXs[1])
            assertTrue(i.x + i.w <= scanXs[2])
            assertTrue(i.y > row.y0)
            assertTrue(i.y + i.size < row.y1)
        }
    }

    @Test fun aScannedCellKeepsTheRoomForItsInk() {
        val original = fixture("scanned-table.pdf")
        val def = defineScan(more = ""","inkBoxes":${inkJson { r, c -> if (r == 1 && c == 1) listOf(205, 300, 650, 664, 10, 8) else null }}""")
        val res = apply(original, def)
        val m = res.pages[0].tables[0].cells.first { it.row == 1 && it.col == 1 }.minSize!!
        assertEquals(listOf(102.0, 22.0), listOf(m.width, m.height))
        fun widths(w1: Int) = """{"type":"resizeTable","tableId":"t-scan","colWidths":[140,$w1,120,90]}"""
        rejects("scanned content and can't be smaller than 102\\.0 × 22\\.0 pt") { apply(original, def, widths(100)) }
        rejects("can't be smaller") { apply(original, def, """{"type":"resizeTable","tableId":"t-scan","rowHeights":[30,20,26,26,26]}""") }
        apply(original, def, widths(102))
        apply(original, def, """{"type":"setCellText","tableId":"t-scan","row":1,"col":1,"text":"x"}""", widths(60))
    }

    @Test fun insertingAColumnWithShrinkKeepsScannedColumnsAsWideAsTheirInk() {
        val original = fixture("scanned-table.pdf")
        fun ink(x1s: List<Int>) = ""","inkBoxes":${inkJson { r, c -> if (r == 2) listOf(scanXs[c] + 4, x1s[c], 624, 631, 7, 7) else null }}"""
        val insert = """{"type":"tableInsertCol","tableId":"t-scan","index":0,"position":"right","fit":"shrink"}"""
        // Last column: ink to 535, so at least 535 − 450 + 2 = 87 pt; a plain proportional shrink would give it 63.75.
        val t = apply(original, defineScan(more = ink(listOf(100, 230, 360, 535))), insert).pages[0].tables[0]
        val k = (480.0 - 140 - 87) / (480 - 90)
        assertEquals(listOf(140 * k, 140.0, 130 * k, 120 * k, 87.0).map { Math.round(it * 100) / 100.0 }, t.cols.map { Math.round((it.x1 - it.x0) * 100) / 100.0 })
        close(540.0, t.bbox.x1, 6)
        rejects("other columns can't shrink enough") { apply(original, defineScan(more = ink(listOf(195, 325, 445, 535))), insert) }
    }

    /**
     * helpers.ts `rasterize`: axis-aligned table drawings (fills and straight strokes), `scale` px per pt, pixel centres
     * sampled. Stroke ends joined to a perpendicular segment of the same path get a miter square; free ends are butt.
     * A colour key per pixel ("" = unpainted), row 0 at `area.y1`.
     */
    private fun rasterize(paths: List<PathItem>, area: Rect, scale: Double, what: String): List<List<String>> {
        val w = Math.round((area.x1 - area.x0) * scale).toInt()
        val h = Math.round((area.y1 - area.y0) * scale).toInt()
        val img = List(h) { MutableList(w) { "" } }
        fun paintRect(x0: Double, y0: Double, x1: Double, y1: Double, key: String) {
            for (j in 0 until h) {
                val y = area.y1 - (j + 0.5) / scale
                if (y < y0 || y > y1) continue
                for (i in 0 until w) {
                    val x = area.x0 + (i + 0.5) / scale
                    if (x >= x0 && x <= x1) img[j][i] = key
                }
            }
        }
        fun key(v: List<Double>) = v.joinToString(",") { BigDecimal(it).setScale(2, RoundingMode.HALF_UP).toPlainString() }
        for (p in paths) {
            if ((p.paint == "fill" || p.paint == "fillStroke") && what != "stroke") {
                for (r in p.rects) paintRect(r.x0, r.y0, r.x1, r.y1, key(p.fill.values))
                if (p.segments.isNotEmpty()) {
                    val xs = p.segments.flatMap { listOf(it.x0, it.x1) }
                    val ys = p.segments.flatMap { listOf(it.y0, it.y1) }
                    paintRect(xs.min(), ys.min(), xs.max(), ys.max(), key(p.fill.values))
                }
            }
            if ((p.paint == "stroke" || p.paint == "fillStroke") && what != "fill") {
                val hw = p.lineWidth / 2
                val k = key(p.stroke.values)
                val segs = p.segments + p.rects.flatMap { r ->
                    listOf(Segment(r.x0, r.y0, r.x1, r.y0), Segment(r.x1, r.y0, r.x1, r.y1), Segment(r.x1, r.y1, r.x0, r.y1), Segment(r.x0, r.y1, r.x0, r.y0))
                }
                fun horiz(s: Segment) = abs(s.y0 - s.y1) < 1e-6
                fun joined(s: Segment, x: Double, y: Double) = segs.any { o ->
                    o !== s && horiz(o) != horiz(s) && ((abs(o.x0 - x) < 1e-6 && abs(o.y0 - y) < 1e-6) || (abs(o.x1 - x) < 1e-6 && abs(o.y1 - y) < 1e-6))
                }
                for (s in segs) {
                    if (hypot(s.x1 - s.x0, s.y1 - s.y0) < 1e-6) continue
                    val e0 = if (joined(s, s.x0, s.y0)) hw else 0.0
                    val e1 = if (joined(s, s.x1, s.y1)) hw else 0.0
                    if (horiz(s)) {
                        val (a, b) = if (s.x0 <= s.x1) (s.x0 - e0) to (s.x1 + e1) else (s.x1 - e1) to (s.x0 + e0)
                        paintRect(a, s.y0 - hw, b, s.y0 + hw, k)
                    } else {
                        val (a, b) = if (s.y0 <= s.y1) (s.y0 - e0) to (s.y1 + e1) else (s.y1 - e1) to (s.y0 + e0)
                        paintRect(s.x0 - hw, a, s.x0 + hw, b, k)
                    }
                }
            }
        }
        return img
    }

    /** Share of differing pixels between two equal-size rasters. */
    private fun rasterDiff(a: List<List<String>>, b: List<List<String>>): Double {
        var diff = 0
        var n = 0
        a.forEachIndexed { j, row -> row.forEachIndexed { i, v -> n++; if (b.getOrNull(j)?.getOrNull(i) != v) diff++ } }
        return if (n > 0) diff.toDouble() / n else 0.0
    }

    /** Fonts held in memory, described as a font directory would be: (name, bytes, source). */
    private class MemoryFonts(private val files: List<Triple<String, ByteArray, String>>) : FontSource {
        private val faces = files.flatMap { (name, bytes, source) ->
            describeFile(bytes, name, source, File(Goldens.root, "fonts/arimo/LICENSE_FONT").readText().take(4000))
        }
        override fun list(): List<FontFace> = faces
        override fun bytes(face: FontFace): ByteArray = files.first { it.first == face.file }.second
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xff) shl 8) or (b[at + 1].toInt() and 0xff)
    private fun u32(b: ByteArray, at: Int) = (u16(b, at) shl 16) or u16(b, at + 2)
    private fun put32(b: ByteArray, at: Int, v: Int) { for (k in 0..3) b[at + k] = (v ushr (24 - 8 * k)).toByte() }

    /** Table offsets by tag. */
    private fun tables(b: ByteArray) = (0 until u16(b, 4)).associate { i -> String(b, 12 + 16 * i, 4, Charsets.ISO_8859_1) to u32(b, 20 + 16 * i) }

    /** A .ttc of whole fonts, each kept in place with its table offsets moved by its base. */
    private fun ttc(fonts: List<ByteArray>): ByteArray {
        fun pad(n: Int) = (n + 3) and 3.inv()
        val out = ByteArray(fonts.fold(12 + 4 * fonts.size) { s, f -> s + pad(f.size) })
        "ttcf".toByteArray().copyInto(out)
        put32(out, 4, 0x00010000)
        put32(out, 8, fonts.size)
        var base = 12 + 4 * fonts.size
        fonts.forEachIndexed { i, f ->
            put32(out, 12 + 4 * i, base)
            f.copyInto(out, base)
            for (t in 0 until u16(f, 4)) put32(out, base + 20 + 16 * t, u32(f, 20 + 16 * t) + base)
            base += pad(f.size)
        }
        return out
    }
}
