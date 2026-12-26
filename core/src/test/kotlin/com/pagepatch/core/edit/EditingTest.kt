package com.pagepatch.core.edit

import com.pagepatch.core.Color
import com.pagepatch.core.Goldens
import com.pagepatch.core.Rect
import com.pagepatch.core.TestFonts
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.PageModel
import com.pagepatch.core.model.analyzeDocument
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EditingTest {
    private val original = Goldens.fixture("latin-standard14").readBytes()
    private val page: PageModel = analyzeDocument(loadPdf(original).doc)[0].model
    private fun op(s: String) = Json.parse(s)
    private fun golden(name: String) = Json.parse(File(Goldens.root, "golden/edits/$name.json").readText()).obj.getValue("ops").arr

    @Test
    fun undoRedoAndRevertAllWorkOnTheOpList() {
        val a = op("""{"type":"deleteElement","elementId":"x"}""")
        val b = op("""{"type":"deleteElement","elementId":"y"}""")
        val h = History().append(listOf(a)).append(listOf(b))
        assertEquals(listOf(a), h.undo().ops)
        assertEquals(listOf(a, b), h.undo().redo().ops)
        val reverted = h.revertAll()
        assertTrue(reverted.ops.isEmpty())
        assertEquals("one redo brings every change back", listOf(a, b), reverted.redo().ops)
        assertFalse("a new change drops the redo stack", h.undo().append(listOf(b)).canRedo)
        assertEquals(listOf(b), h.remove(0).ops)
    }

    @Test
    fun aTapFindsTheBoxUnderItOrTheNearestWithinTheSlop() {
        assertEquals("b-p0-page0-o6", boxAt(page, 100.0, 770.0, 0.0)?.id)
        assertNull(boxAt(page, 100.0, 750.0, 5.0))
        assertEquals("b-p0-page0-o6", boxAt(page, 100.0, 750.0, 20.0)?.id)
    }

    @Test
    fun aDraggedBoxSnapsItsEdgesAndCentreToThePageAndOtherBoxes() {
        val box = page.textBoxes[1].bbox
        val targets = snapTargets(page, page.textBoxes[1].id)
        val moved = Rect(box.x0 + 3, box.y0 + 20, box.x1 + 3, box.y1 + 20)
        val s = snapRect(moved, targets, 5.0)
        assertEquals(-3.0, s.dx, 1e-9)
        assertEquals(60.0, s.guideX!!, 1e-9)
        assertEquals("no edge within 5 pt", 0.0, s.dy, 1e-9)
        assertNull(snapRect(moved, targets, 2.0).guideX)
    }

    @Test
    fun aMoveOnAWhitePageIsTheGoldenOpAndSavesTheGoldenBytes() {
        val move = moveOp(page, emptyList(), "b-p0-page0-o6", touchPt(25.49), touchPt(-40.02)) { Color("rgb", listOf(1.0, 1.0, 1.0)) }
        assertEquals(golden("move-box").single(), move)
        val r = applyEdits(original, listOf(EditOp.parse(move)), TestFonts)
        assertArrayEquals(File(Goldens.root, "golden/edits/move-box.pdf").readBytes(), r.bytes)
    }

    @Test
    fun aMoveOntoColourGetsThatFillAndBackOntoWhiteDropsIt() {
        val blue = Color("rgb", listOf(0.2, 0.4, 0.8))
        val onto = moveOp(page, emptyList(), "b-p0-page0-o6", 0.0, -100.0) { blue }
        assertEquals(blue.values.map { Json.Num(it) }, onto.obj.getValue("background").obj.getValue("values").arr)
        val back = moveOp(page, listOf(onto), "b-p0-page0-o6", 0.0, 100.0) { null }
        assertEquals(Json.Null, back.obj["background"])
        assertNull("never filled, nothing to drop", moveOp(page, emptyList(), "b-p0-page0-o6", 0.0, 100.0) { null }.obj["background"])
    }

    @Test
    fun theRingColourIsTheMostFrequentColourAroundTheBox() {
        val w = 100
        val h = 100
        val pixels = IntArray(w * h) { 0xFFFFFFFF.toInt() }
        for (y in 0 until h) for (x in 0 until 50) pixels[y * w + x] = 0xFF3366CC.toInt()
        // 1 px per pt, y up: user space (x, y) is pixel (x, 100 - y).
        val c = ringColor(w, h, { x, y -> pixels[y * w + x] }, 1.0, { x, y -> doubleArrayOf(x, 100 - y) }, Rect(10.0, 40.0, 30.0, 60.0))!!
        assertEquals(listOf(0x33 / 255.0, 0x66 / 255.0, 0xCC / 255.0), c.values)
        assertTrue(isWhite(ringColor(w, h, { x, y -> pixels[y * w + x] }, 1.0, { x, y -> doubleArrayOf(x, 100 - y) }, Rect(70.0, 40.0, 90.0, 60.0))!!))
    }

    @Test
    fun replaceRewritesEveryOccurrenceInTheMatchIgnoringCase() {
        val matches = findMatches(listOf(page), "BROWN")
        assertEquals(listOf("b-p0-page0-o16"), matches.map { it.boxId })
        val r = replaceOp(matches[0], "brown", "red")
        assertTrue(r.obj.getValue("text").str.startsWith("The quick red fox"))
        assertEquals("top to bottom", listOf("b-p0-page0-o6", "b-p0-page0-o16", "b-p0-page0-o46"), findMatches(listOf(page), "r").map { it.boxId })
    }

    @Test
    fun findReachesTableCellsAndReplacesWithSetCellText() {
        val table = analyzeDocument(loadPdf(Goldens.fixture("table").readBytes()).doc)[0].model
        val t = table.tables[0]
        val m = findMatches(listOf(table), "apples").single()
        assertNull(m.boxId)
        assertEquals(1, m.cell!!.row)
        assertEquals(0, m.cell!!.col)
        assertEquals(
            """{"type":"setCellText","tableId":"${t.id}","row":1,"col":0,"text":"Pears"}""",
            replaceOp(m, "APPLES", "Pears").stringify(),
        )
        assertEquals("Insert row below 2", describeOp(op("""{"type":"tableInsertRow","tableId":"t","index":1,"position":"below"}"""), "table"))
        assertEquals("Clear cell R2C1", describeOp(op("""{"type":"setCellText","tableId":"t","row":1,"col":0,"text":""}"""), "table"))
        assertEquals("Fill “city” → “Львів”", describeOp(op("""{"type":"fillField","name":"city","value":"Львів"}"""), "box"))
        assertEquals("Tick “agree”", describeOp(op("""{"type":"fillField","name":"agree","value":true}"""), "box"))
        assertEquals("field:agree", opTarget(op("""{"type":"fillField","name":"agree","value":true}""")))
        assertTrue(gridLocked(listOf(op("""{"type":"resizeTable","tableId":"t","colWidths":[10]}"""))))
        assertFalse(gridLocked(listOf(op("""{"type":"setCellText","tableId":"t","row":1,"col":0,"text":"x"}"""))))
    }

    @Test
    fun newTextAndDuplicatesAreAddTextBoxOps() {
        val bbox = tappedBox(page, 500.0, 300.0, 12.0)
        assertEquals(Rect(500.0, 300.0 - 16.8, 595.0, 300.0), bbox)
        val add = addTextOp(page, "a1", Rect(72.0, 250.0, 300.0, 290.0), "Own font text", 12.0, "Helvetica") { null }
        assertEquals(golden("add-text")[0], add)
        val dup = duplicateOp(page, page.textBoxes[1], "d1", null).obj
        assertEquals("Helvetica", dup.getValue("fontFamily").str)
        assertEquals(12.0, dup.getValue("fontSize").num, 0.0)
        assertTrue(dup.getValue("bbox").obj.getValue("y1").num < page.textBoxes[1].bbox.y0)
    }

    @Test
    fun theChangesListNamesEachOp() {
        assertEquals("Edit text → “Annual Report 2026”", describeOp(golden("s1-latin")[0], "box"))
        assertEquals("Move box (25.5, -40.0 pt)", describeOp(golden("move-box")[0], "box"))
        assertEquals("Style box: colour, right, spacing 1.5", describeOp(golden("text-style")[0], "box"))
        assertEquals(0, opPage(golden("move-box")[0], listOf(page), listOf(page)))
        assertEquals(listOf("Helvetica-Bold", "Helvetica", "Times-Roman", "Courier"), documentFonts(listOf(page)).map { it.name })
    }

    @Test
    fun theUndoOfAChangeKeepsTheScanLayoutsMeasuredAfterIt() {
        val move = op("""{"type":"deleteElement","elementId":"x"}""")
        val tilt = op("""{"type":"deskewPage","pageIndex":0,"angle":1.5,"paper":{"space":"gray","values":[1]}}""")
        val layout = op("""{"type":"scanLayout","pageIndex":0,"lines":[],"paper":{"space":"gray","values":[1]}}""")
        assertEquals(listOf(layout), History().append(listOf(move, layout)).undo().ops)
        // The layout was measured on the straightened page: it goes with the straightening.
        assertEquals(emptyList<Json>(), History().append(listOf(tilt, layout)).undo().ops)
        assertEquals(listOf(tilt), History().append(listOf(layout)).deskew(listOf(tilt)).ops)
        assertEquals(listOf(move), History().append(listOf(move, tilt, layout)).revert(2).ops)
    }

    @Test
    fun thePageListMakesOneArrangeOpPerChangeAndNamesIt() {
        val pages = analyzeDocument(loadPdf(Goldens.fixture("labelled").readBytes()).doc).map { it.model }
        val n = pages.size
        assertEquals(4, n)
        fun describe(ops: List<Json>) = describeOp(ops.last(), "", ops.dropLast(1), n)
        val rotated = listOf(PageArrange(emptyList(), pages).rotate(0))
        assertEquals("Rotate page 1 to 90°", describe(rotated))
        val moved = rotated + PageArrange(rotated, pages).moveBy(0, 1)!!
        assertEquals("Move page 1 to position 2", describe(moved))
        assertEquals(listOf(1, 0) + (2 until n), PageArrange(moved, pages).order)
        val deleted = moved + PageArrange(moved, pages).remove(1)!!
        assertEquals("Delete page 1", describe(deleted))
        val blank = deleted + PageArrange(deleted, pages).insertBlank(0)
        assertEquals("Insert a blank page after page 1", describe(blank))
        val copy = deleted + PageArrange(deleted, pages).duplicate(2)
        assertEquals("Duplicate page 2", describe(copy))
        assertEquals("""{"type":"arrangePages","order":[{"page":0,"rotate":90},{"page":2},{"page":4},{"page":3}],"blanks":[{"copy":2}]}""", copy.last().stringify())
    }

    @Test
    fun aDraggedPageLandsAtItsDropPlace() {
        val pages = analyzeDocument(loadPdf(Goldens.fixture("labelled").readBytes()).doc).map { it.model }
        fun describe(ops: List<Json>) = describeOp(ops.last(), "", ops.dropLast(1), pages.size)
        val down = listOf(PageArrange(emptyList(), pages).moveTo(0, 2)!!)
        assertEquals(listOf(1, 2, 0, 3), PageArrange(down, pages).order)
        assertEquals("Move page 1 to position 3", describe(down))
        val up = down + PageArrange(down, pages).moveTo(3, 0)!!
        assertEquals(listOf(3, 1, 2, 0), PageArrange(up, pages).order)
        assertEquals("Move page 4 to position 1", describe(up))
        assertEquals(null, PageArrange(up, pages).moveTo(3, 0))
        assertEquals(null, PageArrange(up, pages).moveTo(3, 4))
    }

    @Test
    fun aSaveAppliesTheArrangementInPlaceAsTheWebDownloadDoes() {
        val golden = Json.parse(File(Goldens.root, "golden/edits/arrange-pages.json").readText()).obj
        val fixture = Goldens.fixture(golden.getValue("fixture").str.removeSuffix(".pdf")).readBytes()
        val ops = golden.getValue("ops").arr
        val res = applyEdits(fixture, ops.map { EditOp.parse(it) }, TestFonts)
        val saved = savedBytes(res.bytes, ops, res.pages)
        assertArrayEquals(res.bytes, saved.copyOfRange(0, res.bytes.size))
        val doc = loadPdf(saved).doc
        val src = loadPdf(fixture).doc
        assertEquals(3, doc.pageCount())
        assertEquals(listOf(3, 0, 2).map { src.page(it).width() }, doc.pages().map { it.width() })
        assertEquals(listOf(0.0, 90.0, 0.0), doc.pages().map { it.rotation() })
        assertArrayEquals(res.bytes, savedBytes(res.bytes, emptyList(), res.pages))
    }
}
