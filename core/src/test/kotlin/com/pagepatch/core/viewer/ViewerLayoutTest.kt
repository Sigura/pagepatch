package com.pagepatch.core.viewer

import com.pagepatch.core.Goldens
import com.pagepatch.core.pdf.PdfDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerLayoutTest {
    private fun geometry(name: String) = PageGeometry.of(PdfDocument.load(Goldens.fixture(name).readBytes()))

    @Test
    fun aViewportAtTheTopShowsAFewPagesOfTheLargeFixture() {
        // 360×800 dp at density 3: the viewer renders the visible pages and one more on each side.
        val layout = ContinuousLayout(geometry("merged-300"), 1080.0, 2400.0)
        assertEquals(301, layout.pageCount)
        val shown = layout.visiblePages(0.0, extra = 1)
        assertTrue("$shown", shown.first() == 0 && shown.count() <= 5)
        assertEquals(0, layout.currentPage(0.0))
    }

    @Test
    fun theScrollHandleLandsOnThePageItsBubbleShows() {
        val layout = ContinuousLayout(geometry("merged-300"), 1080.0, 2400.0)
        assertTrue(layout.hasScrollHandle)
        for (f in listOf(0.0, 0.1, 0.25, 0.5, 0.77, 1.0)) {
            val y = layout.scrollForHandle(f)
            val page = layout.currentPage(y)
            assertEquals(f, layout.handleFraction(y), 1e-9)
            assertTrue("fraction $f: page $page is not on screen", page in layout.visiblePages(y))
        }
        assertEquals(300, layout.currentPage(layout.scrollForHandle(1.0)))
        assertEquals(0, layout.currentPage(layout.scrollForHandle(0.0)))
    }

    @Test
    fun goToPageScrollsThePageToTheTop() {
        val layout = ContinuousLayout(geometry("merged-300"), 1080.0, 2400.0)
        for (p in listOf(0, 1, 150, 299)) assertEquals(p, layout.currentPage(layout.scrollFor(p)))
    }

    @Test
    fun oneLandscapeOrPortraitPageHasNoScrollHandle() {
        val layout = ContinuousLayout(geometry("scanned"), 1080.0, 2400.0)
        assertFalse(layout.hasScrollHandle)
        assertEquals(0.0, layout.handleFraction(100.0), 0.0)
    }

    @Test
    fun labelsNameTheBubbleAndGoToPage() {
        val doc = PdfDocument.load(Goldens.fixture("labelled").readBytes())
        val labels = Navigation(doc).pageLabels
        assertEquals("ii", pageIndicator(1, 4, labels))
        assertEquals("2 / 4", pageIndicator(1, 4, null))
        assertEquals(2, resolvePageInput("A-1", 4, labels))
        assertEquals(3, resolvePageInput(" 4 ", 4, labels))
        assertNull(resolvePageInput("5", 4, labels))
        assertNull(resolvePageInput("iii", 4, labels))
    }

    @Test
    fun rotatedPagesSwapWidthAndHeight() {
        val g = PageGeometry(com.pagepatch.core.Rect(0.0, 0.0, 595.0, 842.0), 90)
        assertEquals(842.0, g.width, 0.0)
        assertEquals(595.0, g.height, 0.0)
        assertEquals(90, normalizedRotation(-270.0))
        assertEquals(0, normalizedRotation(45.0))
    }

    @Test
    fun destinationsAndTapsMapBetweenPagesAndTheDocument() {
        val doc = PdfDocument.load(Goldens.fixture("links").readBytes())
        // A short viewport, so that no scroll position is clamped.
        val layout = ContinuousLayout(PageGeometry.of(doc), 1080.0, 400.0)
        val nav = Navigation(doc)
        // The first link on page 1 goes to page 3 at XYZ 72 700: its top edge lands at the top of the viewport.
        val link = nav.linkAt(0, 150.0, 690.0)!!
        val dest = link.target.dest!!
        assertEquals(2, dest.pageIndex)
        val pageHeight = doc.page(2).cropBox()[3]
        assertEquals(layout.top(2) + (pageHeight - 700) * layout.scale, layout.scrollForDestination(dest), 1e-9)
        assertNull(nav.linkAt(0, 50.0, 690.0))
        val p = layout.pageToDocument(2, 72.0, 700.0)
        val back = layout.documentToPage(p[0], p[1])!!
        assertEquals(2, back.pageIndex)
        assertEquals(72.0, back.x, 1e-9)
        assertEquals(700.0, back.y, 1e-9)
        assertNull("the gap between pages", layout.documentToPage(p[0], layout.top(1) - 1))
    }

    @Test
    fun theColumnUnderAPointLeavesOutTheOtherColumnAndALargerHeading() {
        fun line(x0: Double, x1: Double, top: Double, h: Double = 12.0) = com.pagepatch.core.Rect(x0, top, x1, top + h)
        val heading = line(50.0, 550.0, 20.0, 20.0)
        val left = (0 until 10).map { line(50.0, if (it == 9) 160.0 else 280.0, 50.0 + 14 * it) }
        val right = (0 until 10).map { line(320.0, 550.0, 50.0 + 14 * it) }
        val lines = listOf(heading) + left + right
        assertEquals(com.pagepatch.core.Rect(50.0, 50.0, 280.0, 188.0), textColumnAt(lines, 100.0, 120.0))
        assertEquals(com.pagepatch.core.Rect(320.0, 50.0, 550.0, 188.0), textColumnAt(lines, 400.0, 60.0))
        assertNull("far from any line", textColumnAt(lines, 100.0, 400.0))
    }

    @Test
    fun theColumnOfAFixturePageHoldsTheTappedLine() {
        val doc = PdfDocument.load(Goldens.fixture("cyrillic-subset").readBytes())
        val layout = ContinuousLayout(PageGeometry.of(doc), 1080.0, 2400.0)
        val text = PageText.extract(doc, 0, com.pagepatch.core.model.FontCache())
        val line = text.lines.first()
        val b = text.range(line.start, line.end).quads.first().bounds
        val p = layout.pageToDocument(0, (b.x0 + b.x1) / 2, (b.y0 + b.y1) / 2)
        val col = layout.columnAt(text, p[0], p[1])!!
        val tl = layout.pageToDocument(0, b.x0, b.y1)
        assertTrue("$col", col.x0 <= tl[0] + 1e-6 && col.y0 <= tl[1] + 1e-6 && col.x1 > p[0] && col.y1 > p[1])
        assertTrue("narrower than the page: $col", col.x1 - col.x0 < layout.width(0))
    }

    @Test
    fun fitPageShowsTheWholePageAndFitWidthIsZoomOne() {
        val pages = PageGeometry.of(com.pagepatch.core.blankPages(listOf(612.0 to 792.0, 612.0 to 792.0)))
        // A portrait page in a phone-shaped viewport is limited by its width: zoom 1, as fit width.
        assertEquals(1.0, fitPageZoom(pages, 0, 1080.0, 2400.0), 1e-9)
        // Zoom 1 fits the widest page, so a narrower portrait page beside a landscape one fits above 1.
        val mixed = PageGeometry.of(com.pagepatch.core.blankPages(listOf(612.0 to 792.0, 792.0 to 612.0)))
        assertEquals(792.0 / 612.0, fitPageZoom(mixed, 0, 1080.0, 2400.0), 1e-9)
        // In a landscape window it's the height: the whole page shows, centred, below zoom 1.
        val z = fitPageZoom(pages, 0, 2400.0, 1080.0)
        val layout = ContinuousLayout(pages, 2400.0, 1080.0, z)
        assertEquals(1080.0 - 2 * layout.gap, layout.height(0), 1e-6)
        assertTrue(layout.width(0) <= 2400.0 - 2 * layout.gap)
    }

    @Test
    fun twoColumnsPutPagesInRowsOfTwo() {
        val pages = PageGeometry.of(com.pagepatch.core.blankPages(listOf(612.0 to 792.0, 612.0 to 792.0, 792.0 to 612.0, 612.0 to 792.0, 612.0 to 792.0)))
        val one = ContinuousLayout(pages, 2000.0, 1000.0)
        val two = ContinuousLayout(pages, 2000.0, 1000.0, columns = 2)
        val g = two.gap
        // Zoom 1 fits two of the widest page (792 pt) and three gaps.
        assertEquals((2000.0 - 3 * g) / (2 * 792.0), two.scale, 1e-9)
        assertEquals(2000.0, two.contentWidth, 1e-9)
        assertEquals(two.top(0), two.top(1), 1e-9)
        assertTrue("page 1 is right of page 0", two.left(1) > two.left(0) + two.width(0))
        assertEquals(two.top(2), two.top(3), 1e-9)
        assertEquals(two.top(0) + two.height(0) + g, two.top(2), 1e-9)
        // The landscape page 2 fills its column; page 3 is centred in its own.
        assertEquals(g, two.left(2), 1e-9)
        assertEquals(g + two.width(2) + g + (two.width(2) - two.width(3)) / 2, two.left(3), 1e-9)
        // The odd last page starts a row on the left.
        assertTrue(two.top(4) > two.top(3))
        assertEquals(two.left(0), two.left(4), 1e-9)
        assertTrue(two.totalHeight < one.totalHeight)
        assertEquals("the first row fills the viewport", listOf(0, 1), two.visiblePages(0.0))
        assertEquals("a row starts with its left page", listOf(2, 3), two.visiblePages(two.scrollFor(2)).take(2))
        // A point on the right page of a row is in that page.
        val mid = two.pageToDocument(1, 306.0, 396.0)
        val p = two.documentToPage(mid[0], mid[1])!!
        assertEquals(1, p.pageIndex)
        assertEquals(306.0, p.x, 1e-6)
        assertNull("the gap between the columns", two.documentToPage(two.left(0) + two.width(0) + 1, mid[1]))
        // Fit page with two columns: the page fits the height, below zoom 1.
        val z = fitPageZoom(pages, 0, 2000.0, 1000.0, columns = 2)
        assertEquals(1000.0 - 2 * g, ContinuousLayout(pages, 2000.0, 1000.0, z, columns = 2).height(0), 1e-6)
    }

    @Test
    fun propertiesReadTheVersionAndInfoEntries() {
        val doc = com.pagepatch.core.blankPages(listOf(612.0 to 792.0))
        val info = com.pagepatch.core.pdf.PdfDict(doc.context)
        info.set("Title", com.pagepatch.core.pdf.PdfHexString.fromText("Annual report"))
        info.set("Author", com.pagepatch.core.pdf.PdfHexString.fromText("  "))
        doc.context.trailerInfo.info = doc.context.register(info)
        val p = documentProperties(doc)
        assertEquals("1.7", p.pdfVersion)
        assertEquals("Annual report", p.title)
        assertNull("blank entries are left out", p.author)
        assertNull(p.producer)
    }
}
