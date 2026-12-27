package com.pagepatch.viewer

import androidx.compose.ui.graphics.asAndroidBitmap
import android.graphics.Color
import com.pagepatch.FakeOpener
import com.pagepatch.core.apply
import com.pagepatch.core.viewer.pageIndicator
import com.pagepatch.core.viewer.pageToPixels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/**
 * The viewer state on real fixtures with a fake renderer. Unconfined dispatchers run the core and render work
 * in line, so each action has finished when it returns.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewerStateTest {
    private val files = FakeOpener()
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    /** 360×800 dp at density 3. */
    private fun viewer(name: String, page: Int = 0, zoom: Double = 1.0) =
        ViewerState(files.open(name), scope, Dispatchers.Unconfined, Dispatchers.Unconfined, page, zoom).apply { setViewport(1080.0, 2400.0) }

    private val renderer get() = files.renderers.last()

    @Test
    fun openingTheLargeFileRendersAtMostFivePagesAndExtractsNone() {
        val v = viewer("merged-300")
        assertEquals(301, v.pageCount)
        assertTrue("rendered ${renderer.rendered}", renderer.rendered.size <= 5)
        assertEquals(renderer.rendered.toSet(), v.bitmaps.keys)
        assertEquals(0, v.document.text.extractCount)
        // The file has page labels (i, ii, A-1 and A-2 among them), so the label is shown.
        assertEquals("1", v.indicator)
    }

    @Test
    fun aPageTheRendererCantDrawIsMarkedAndNotRenderedAgain() {
        val failing = FakeOpener(fail = mapOf(0 to IllegalStateException("bad page"), 1 to OutOfMemoryError()))
        val v = ViewerState(failing.open("merged-300"), scope, Dispatchers.Unconfined, Dispatchers.Unconfined, 0, 1.0).apply { setViewport(1080.0, 2400.0) }
        assertEquals(PageFailure.UNREADABLE, v.failedPages[0])
        assertEquals(PageFailure.TOO_LARGE, v.failedPages[1])
        assertTrue(0 !in v.bitmaps && 1 !in v.bitmaps)
        assertTrue(2 in v.bitmaps)
        val tries = failing.renderers.last().rendered.count { it == 0 }
        v.scrollBy(0.0, 10.0)
        v.toggleNight()
        assertEquals(tries, failing.renderers.last().rendered.count { it == 0 })
    }

    @Test
    fun aResizeKeepsThePlaceOnTheShownPage() {
        val v = viewer("merged-300")
        v.scrollBy(0.0, v.layout.top(40) + v.layout.height(40) * 0.3)
        // A side panel takes a third of the width: the view stays 30 % down page 40, not at its top.
        v.setViewport(720.0, 2400.0)
        assertEquals(40, v.layout.visiblePages(v.scrollY).first())
        assertEquals(0.3, (v.scrollY - v.layout.top(40)) / v.layout.height(40), 1e-9)
    }

    @Test
    fun scrollingRendersTheNewPagesAndDropsTheOldOnes() {
        val v = viewer("merged-300")
        v.scrollBy(0.0, v.layout.top(40))
        assertEquals(40, v.currentPage)
        val near = v.layout.visiblePages(v.scrollY, extra = 1)
        assertEquals(near.toSet(), v.bitmaps.keys)
        assertTrue(0 !in v.bitmaps)
        // Scrolling stops at the ends and reports how much it used.
        val (_, used) = v.scrollBy(0.0, -1e9)
        assertEquals(-v.layout.top(40), used, 1e-6)
        assertEquals(0.0, v.scrollY, 0.0)
    }

    @Test
    fun zoomKeepsThePointUnderTheFingersAndRendersSharpAfterThePinch() {
        val v = viewer("cyrillic-subset")
        val before = v.layout.documentToPage(v.scrollX + 300, v.scrollY + 500)!!
        val renders = renderer.rendered.size
        v.startZoomGesture()
        v.zoomBy(2.0, 300.0, 500.0)
        assertEquals(2.0, v.zoom, 0.0)
        val after = v.layout.documentToPage(v.scrollX + 300, v.scrollY + 500)!!
        assertEquals(before.x, after.x, 1e-6)
        assertEquals(before.y, after.y, 1e-6)
        // During the pinch the old bitmap is kept and drawn scaled.
        assertEquals(renders, renderer.rendered.size)
        v.endZoomGesture()
        assertEquals(v.layout.scale, v.bitmaps[0]!!.scale, 1e-9)
        assertTrue(renderer.rendered.size > renders)
        v.doubleTap(300.0, 500.0)
        assertEquals(1.0, v.zoom, 0.0)
    }

    @Test
    fun atDeepZoomThePartOnScreenRendersSharpOverTheCappedPage() {
        val v = viewer("cyrillic-subset")
        assertTrue("fit width needs no sharp part", v.details.isEmpty())
        v.setZoom(8.0, 540.0, 1200.0)
        val g = v.document.geometry[0]
        val s = v.layout.scale
        assertTrue("the page bitmap is capped", v.bitmaps[0]!!.scale < s)
        // MAX_PIXELS, give or take the rounding of each side to whole pixels.
        val base = v.bitmaps[0]!!.bitmap
        assertTrue(base.width.toDouble() * base.height <= ViewerState.MAX_PIXELS + base.width + base.height + 1)
        val d = v.details.getValue(0)
        assertEquals(s, d.area.scale, 0.0)
        // The sharp part covers the viewport and a quarter of it past each edge, inside the page.
        val x = (v.scrollX - v.layout.left(0)).toInt()
        val y = (v.scrollY - v.layout.top(0)).toInt()
        assertEquals(listOf(x - 270, y - 600, 1080 + 540, 2400 + 1200), listOf(d.area.left, d.area.top, d.bitmap.width, d.bitmap.height))
        assertEquals(listOf(0, (g.width * s).roundToInt(), (g.height * s).roundToInt(), d.area.left, d.area.top, d.bitmap.width, d.bitmap.height), renderer.regions.single())

        // A scroll inside the margin keeps it; one past it renders the new part.
        v.scrollBy(200.0, 400.0)
        assertEquals(1, renderer.regions.size)
        v.scrollBy(200.0, 400.0)
        assertEquals(2, renderer.regions.size)
        assertTrue(v.details.getValue(0).area.covers(s, false, intArrayOf(x + 400, y + 800, x + 1480, y + 3200)))

        // Night reading renders it again, filtered; back at fit width the page bitmap is sharp and the part goes.
        v.toggleNight()
        assertTrue(v.details.getValue(0).area.night)
        assertEquals(3, renderer.regions.size)
        v.setZoom(1.0)
        assertTrue(v.details.isEmpty())
    }

    @Test
    fun doubleTapOnTextZoomsToItsColumnAndElsewhereTo200Percent() {
        val v = viewer("cyrillic-subset")
        val text = v.document.text.page(0)
        val b = text.range(text.lines[0].start, text.lines[0].end).quads.first().bounds
        val tap = v.toViewport(0, (b.x0 + b.x1) / 2, (b.y0 + b.y1) / 2)
        val col = v.layout.columnAt(text, v.scrollX + tap[0], v.scrollY + tap[1])!!
        val colWidth = (col.x1 - col.x0) / v.layout.scale
        v.doubleTap(tap[0], tap[1])
        assertEquals(1080.0 * (1 - 2 * ViewerState.COLUMN_MARGIN), colWidth * v.layout.scale, 1e-6)
        // The tapped line stays at the same height, and the column is centred.
        assertEquals(tap[1], v.toViewport(0, b.x0, (b.y0 + b.y1) / 2)[1], 1e-6)
        val after = v.layout.columnAt(text, v.scrollX + 540.0, v.scrollY + tap[1])!!
        assertEquals(540.0, (after.x0 + after.x1) / 2 - v.scrollX, 1e-6)
        v.doubleTap(540.0, tap[1])
        assertEquals(1.0, v.zoom, 0.0)

        val scan = viewer("scanned")
        scan.doubleTap(300.0, 500.0)
        assertEquals(2.0, scan.zoom, 0.0)
    }

    @Test
    fun findStepsThroughMatchesAndScrollsToThem() {
        val v = viewer("merged-300")
        v.openFind()
        v.updateQuery("привет")
        v.findNext()
        val first = v.hit!!
        assertEquals(FindStatus.FOUND, v.findStatus)
        assertEquals("привет", first.range.text.lowercase())
        assertTrue("page ${first.pageIndex} is shown", first.pageIndex in v.layout.visiblePages(v.scrollY))
        v.findNext()
        val second = v.hit!!
        assertTrue(second.pageIndex > first.pageIndex || second.range.start > first.range.start)
        v.findNext(backward = true)
        assertEquals(first.pageIndex, v.hit!!.pageIndex)
        assertEquals(first.range.start, v.hit!!.range.start)
        // Only the pages up to the matches were read.
        assertTrue("extracted ${v.document.text.extractCount}", v.document.text.extractCount < 301)
        v.updateQuery("no such words anywhere")
        v.findNext()
        assertNull(v.hit)
        assertEquals(FindStatus.NOT_FOUND, v.findStatus)
    }

    @Test
    fun aMatchBecomesASelectionWhoseHandlesDrag() {
        val v = viewer("cyrillic-subset")
        v.openFind()
        v.updateQuery("редактора")
        v.findNext()
        v.selectHit()
        val s = v.selection!!
        assertEquals("редактора", v.selectedText)
        // Dragging the end handle to the end of the next line's first word extends the selection.
        val next = s.text.range(s.text.text.indexOf("Съешь"), s.text.text.indexOf("Съешь") + 5).quads.last().points
        val p = v.toViewport(0, next[2] - 0.5, next[3] + 2)
        v.dragHandle(start = false, p[0], p[1])
        assertEquals("редактора.\nСъешь", v.selectedText)
        v.clearSelection()
        assertNull(v.selection)
    }

    @Test
    fun aLongPressSelectsAWord() {
        val v = viewer("cyrillic-subset")
        val text = v.document.text.page(0)
        val at = text.text.indexOf("редактора")
        val q = text.range(at + 2, at + 3).quads[0].points
        val p = v.toViewport(0, (q[0] + q[2]) / 2, (q[1] + q[5]) / 2)
        var ticks = 0
        v.longPress(p[0], p[1]) { ticks++ }
        assertEquals("редактора", v.selectedText)
        assertEquals("one haptic tick for the selection", 1, ticks)
    }

    @Test
    fun goToPageTakesLabelsAndNumbers() {
        val v = viewer("labelled")
        assertEquals(listOf("i", "ii", "A-1", "A-2"), v.labels)
        assertEquals("i", v.indicator)
        assertTrue(v.goTo("A-1"))
        assertEquals(2, v.currentPage)
        assertEquals("A-1", v.indicator)
        assertTrue(v.goTo("2"))
        assertEquals(1, v.currentPage)
        assertFalse(v.goTo("9"))
        assertFalse(v.goTo("B-1"))
    }

    @Test
    fun outlineItemsGoToTheirPages() {
        val v = viewer("merged-300")
        val outline = v.outline!!
        assertEquals(185, outline.size)
        val item = outline[100]
        v.follow(item.target)
        assertEquals(item.target.dest!!.pageIndex, v.currentPage)
    }

    @Test
    fun linksScrollInsideTheFileAndAskBeforeLeavingIt() {
        val v = viewer("links")
        // Page 1's first link: page 3 at XYZ 72 700.
        val inside = v.toViewport(0, 150.0, 690.0)
        v.tap(inside[0], inside[1])
        assertEquals(2, v.currentPage)
        assertEquals(v.layout.scrollForDestination(v.document.navigation.linkAt(0, 150.0, 690.0)!!.target.dest!!), v.scrollY, 1e-9)
        assertFalse("a link tap does not hide the bars", v.barsHidden)

        v.goToPage(0)
        val url = v.document.navigation.links(0).first { it.target.url?.startsWith("https://") == true }
        val c = v.toViewport(0, (url.rect[0] + url.rect[2]) / 2, (url.rect[1] + url.rect[3]) / 2)
        v.tap(c[0], c[1])
        assertEquals("https://example.com/a/c%20d?q=1%202#top", v.pendingUrl)
        assertTrue("the question keeps the bars", v.showBars)
        v.dismissUrl()
        assertNull(v.pendingUrl)
    }

    @Test
    fun aTapHidesAndShowsTheBarsButFindKeepsThem() {
        val v = viewer("cyrillic-subset")
        assertTrue(v.showBars)
        // The gap left of the page: no link there.
        v.tap(2.0, 1200.0)
        assertFalse(v.showBars)
        v.tap(2.0, 1200.0)
        assertTrue(v.showBars)
        v.tap(2.0, 1200.0)
        v.openFind()
        assertTrue("find shows the bars", v.showBars)
        v.tap(2.0, 1200.0)
        assertTrue("taps keep them while find is open", v.showBars)
        v.closeFind()
        v.tap(2.0, 1200.0)
        assertFalse(v.showBars)
    }

    @Test
    fun anEdgeSwipeBringsBackTheAppBarsUntilTheyHideByThemselves() {
        val v = viewer("cyrillic-subset")
        v.systemBarsRevealed()
        assertFalse("bars already shown are not marked as revealed", v.barsRevealed)
        v.tap(2.0, 1200.0)
        v.systemBarsRevealed()
        assertTrue(v.showBars)
        v.autoHideBars()
        assertFalse(v.showBars)
        // A tap while revealed keeps the bars toggled by hand: the timer no longer hides them.
        v.systemBarsRevealed()
        v.tap(2.0, 1200.0)
        v.tap(2.0, 1200.0)
        v.autoHideBars()
        assertTrue(v.showBars)
        // Find opened after a swipe keeps the bars when the timer runs out, and after it closes.
        v.tap(2.0, 1200.0)
        v.systemBarsRevealed()
        v.openFind()
        v.autoHideBars()
        v.closeFind()
        assertTrue(v.showBars)
    }

    @Test
    fun theScrollHandleIsHiddenForOnePageAndItsBubbleNamesThePageItLandsOn() {
        assertFalse(viewer("cyrillic-subset").hasScrollHandle)
        val v = viewer("merged-300")
        assertTrue(v.hasScrollHandle)
        v.dragScrollHandle(0.5)
        assertTrue(v.handleDragging)
        val page = v.layout.currentPage(v.layout.scrollForHandle(0.5))
        assertEquals(page, v.currentPage)
        assertEquals(pageIndicator(page, 301, v.labels), v.indicator)
        assertEquals(0.5, v.handleFraction, 1e-9)
        assertTrue(page in v.bitmaps)
        v.endScrollHandleDrag()
        assertFalse(v.handleDragging)
    }

    @Test
    fun nightReadingInvertsAllButTheImages() {
        val v = viewer("image-table")
        val day = v.bitmaps[0]!!
        assertFalse(day.night)
        v.toggleNight()
        val night = v.bitmaps[0]!!
        assertTrue(night.night)
        val g = v.document.geometry[0]
        val m = pageToPixels(g.view, g.rotate.toDouble(), night.scale)
        val areas = v.document.imageAreas(0) {}
        assertEquals(2, areas.size)
        for (a in areas) {
            val b = a.bounds
            val p = apply(m, (b.x0 + b.x1) / 2, (b.y0 + b.y1) / 2)
            val x = p[0].toInt()
            val y = p[1].toInt()
            assertEquals("inside an image", day.bitmap.asAndroidBitmap().getPixel(x, y), night.bitmap.asAndroidBitmap().getPixel(x, y))
        }
        // (2, 2) is white page background in the fake render, and outside both images.
        assertEquals("outside the images", Color.BLACK, night.bitmap.asAndroidBitmap().getPixel(2, 2))
        v.toggleNight()
        assertEquals(Color.WHITE, v.bitmaps[0]!!.bitmap.asAndroidBitmap().getPixel(2, 2))
    }

    @Test
    fun atDeepZoomNightReadingLeavesTheImagesOfTheSharpPart() {
        val v = viewer("image-table")
        val areas = v.document.imageAreas(0) {}
        val image = areas[0].bounds
        v.setZoom(8.0)
        v.reveal(0, image)
        v.toggleNight()
        val d = v.details.getValue(0)
        assertTrue(d.area.night)
        val g = v.document.geometry[0]
        val m = pageToPixels(g.view, g.rotate.toDouble(), d.area.scale)
        // Detail pixels are page pixels less the part's top-left corner.
        fun pixel(x: Double, y: Double): Int {
            val p = apply(m, x, y)
            return d.bitmap.asAndroidBitmap().getPixel(p[0].toInt() - d.area.left, p[1].toInt() - d.area.top)
        }
        assertEquals("inside an image", Color.WHITE, pixel((image.x0 + image.x1) / 2, (image.y0 + image.y1) / 2))
        // Just left of the image, still in the sharp part, is page background: inverted.
        val p = apply(m, image.x0, (image.y0 + image.y1) / 2)
        assertTrue(p[0].toInt() - 4 > d.area.left)
        assertTrue(areas.none { val b = it.bounds; image.x0 - 4 / d.area.scale in b.x0..b.x1 && (image.y0 + image.y1) / 2 in b.y0..b.y1 })
        assertEquals("outside the images", Color.BLACK, d.bitmap.asAndroidBitmap().getPixel(p[0].toInt() - 4 - d.area.left, p[1].toInt() - d.area.top))
    }

    @Test
    fun closingStopsTheWorkAndClosesTheRenderer() {
        val v = viewer("merged-300")
        v.close()
        assertTrue(renderer.closed)
    }
}
