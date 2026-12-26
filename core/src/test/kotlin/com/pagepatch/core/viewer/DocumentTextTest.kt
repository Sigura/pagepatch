package com.pagepatch.core.viewer

import com.pagepatch.core.Goldens
import com.pagepatch.core.pdf.PdfDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Find across the 300-page fixture: the pages agree with golden/models, and pages are extracted only as needed. */
class DocumentTextTest {
    private val query = "Привет"
    private fun text() = DocumentText(PdfDocument.load(Goldens.fixture("merged-300").readBytes()))

    /** Pages whose text boxes in the reference engine's page models contain the query. */
    private val goldenPages: List<Int> by lazy {
        Goldens.model("merged-300").obj.getValue("pages").arr.filter { p -> p.obj.getValue("textBoxes").arr.any { query in it.obj.getValue("text").str } }
            .map { it.obj.getValue("pageIndex").num.toInt() }
    }

    @Test
    fun findAllReturnsTheGoldenPages() {
        val t = text()
        val pages = ArrayList<Int>()
        t.findAll(query) { p, hits -> if (hits.isNotEmpty()) pages.add(p) }
        assertEquals(goldenPages, pages)
        assertEquals(301, t.extractCount)
    }

    @Test
    fun findNextStepsThroughHitsExtractingOnlyWhatItNeeds() {
        val t = text()
        val first = t.findNext(query, fromPage = 0)!!
        assertEquals(goldenPages[0], first.pageIndex)
        assertEquals(query, first.range.text)
        assertEquals(goldenPages[0] + 1, t.extractCount)
        val second = t.findNext(query, first.pageIndex, first.range.start)!!
        assertEquals(goldenPages[1], second.pageIndex)
        assertEquals(goldenPages[1] + 1, t.extractCount)
        val back = t.findNext(query, second.pageIndex, second.range.start, backward = true)!!
        assertEquals(goldenPages[0], back.pageIndex)
        assertEquals("cached pages are not extracted again", goldenPages[1] + 1, t.extractCount)
    }

    @Test
    fun findNextWrapsAroundTheDocument() {
        val t = text()
        val last = goldenPages.last()
        val wrapped = t.findNext(query, fromPage = last + 1)!!
        assertEquals(goldenPages[0], wrapped.pageIndex)
        val before = t.findNext(query, fromPage = goldenPages[0], afterOffset = 0, backward = true)!!
        assertEquals(last, before.pageIndex)
    }

    @Test
    fun aQueryWithNoMatchVisitsEveryPageOnce() {
        val t = text()
        assertNull(t.findNext("no such text anywhere", 5))
        assertEquals(301, t.extractCount)
    }

    @Test
    fun matchesAreCountedAndEachHitHasItsNumber() {
        val t = text()
        val all = ArrayList<SearchHit>()
        t.findAll(query) { p, hits -> hits.forEach { all.add(SearchHit(p, it)) } }
        val count = t.countMatches(query)
        assertEquals(all.size, count.total)
        assertTrue("the fixture has several matches", count.total > 1)
        val first = t.findNext(query, fromPage = 0)!!
        assertEquals(1, count.numberOf(first))
        val second = t.findNext(query, first.pageIndex, first.range.start)!!
        assertEquals(2, count.numberOf(second))
        val last = t.findNext(query, fromPage = 0, afterOffset = 0, backward = true)!!
        assertEquals(count.total, count.numberOf(last))
        assertEquals(0, t.countMatches("no such text anywhere").total)
    }

    @Test
    fun cancellingStopsTheSearch() {
        val t = text()
        var calls = 0
        val cancel = RuntimeException("cancelled")
        val thrown = runCatching { t.findAll(query, checkCancel = { if (++calls > 20) throw cancel }) { _, _ -> } }.exceptionOrNull()
        assertTrue(thrown === cancel)
        assertTrue("extracted ${t.extractCount} pages before the cancel", t.extractCount < 20)
    }
}
