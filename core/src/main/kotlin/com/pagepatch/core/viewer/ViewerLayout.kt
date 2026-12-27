package com.pagepatch.core.viewer

import com.pagepatch.core.Rect
import com.pagepatch.core.jsHypot
import com.pagepatch.core.apply
import com.pagepatch.core.invert
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.rectFromPoints

/** A page as the viewer shows it: its view rectangle (crop box) and rotation, and its size once rotated, in points. */
class PageGeometry(val view: Rect, val rotate: Int) {
    val width: Double get() = if (rotate % 180 == 0) view.x1 - view.x0 else view.y1 - view.y0
    val height: Double get() = if (rotate % 180 == 0) view.y1 - view.y0 else view.x1 - view.x0

    companion object {
        fun of(doc: PdfDocument): List<PageGeometry> = doc.pages().map { p ->
            val cb = p.cropBox()
            PageGeometry(Rect(cb[0], cb[1], cb[0] + cb[2], cb[1] + cb[3]), normalizedRotation(p.rotation()))
        }
    }
}

/**
 * The zoom of [ContinuousLayout] at which page `pageIndex` fits the viewport whole, gaps included. Zoom 1 fits the
 * widest page's width (`columns` of them side by side), so a page taller than the viewport fits below 1.
 */
fun fitPageZoom(pages: List<PageGeometry>, pageIndex: Int, viewportWidth: Double, viewportHeight: Double, gap: Double = 8.0, columns: Int = 1): Double {
    val page = pages[pageIndex]
    val room = viewportWidth - (columns + 1) * gap
    val scale = minOf(room / (columns * page.width), (viewportHeight - 2 * gap) / page.height)
    return scale * columns * pages.maxOf { it.width } / room
}

/** A point in a page's user space. */
class PagePoint(val pageIndex: Int, val x: Double, val y: Double)

/**
 * Pages stacked vertically for continuous scrolling, in pixels: one scale for all pages, `zoom` 1 fitting the
 * widest page to `viewportWidth`, and `gap` pixels between pages and around them. `order` lists the page
 * indices top to bottom (edit mode's display order); a page left out is not shown. With `columns` 2, pages go
 * in rows of two, left to right, each centred in a column as wide as the widest page; zoom 1 fits a row.
 */
class ContinuousLayout(
    private val pages: List<PageGeometry>,
    viewportWidth: Double,
    val viewportHeight: Double,
    zoom: Double = 1.0,
    val gap: Double = 8.0,
    order: List<Int>? = null,
    val columns: Int = 1,
) {
    val scale: Double = zoom * (viewportWidth - (columns + 1) * gap) / (columns * (pages.maxOfOrNull { it.width } ?: 1.0))
    private val shown: IntArray = order?.filter { it in pages.indices }?.distinct()?.toIntArray() ?: IntArray(pages.size) { it }
    private val slots = IntArray(pages.size) { -1 }.also { s -> shown.forEachIndexed { pos, k -> s[k] = pos } }
    private val tops = DoubleArray(pages.size)
    private val lefts = DoubleArray(pages.size)
    private val columnWidth = (pages.maxOfOrNull { it.width } ?: 0.0) * scale
    val totalHeight: Double

    init {
        var y = gap
        for (row in shown.indices step columns) {
            var rowHeight = 0.0
            for (slot in row until minOf(row + columns, shown.size)) {
                val k = shown[slot]
                tops[k] = y
                lefts[k] = gap + (slot - row) * (columnWidth + gap) + (columnWidth - width(k)) / 2
                rowHeight = maxOf(rowHeight, height(k))
            }
            y += rowHeight + gap
        }
        totalHeight = y
        // Pages that are not shown sit below the end, so scrolling to one stops at the bottom.
        for (k in pages.indices) if (slots[k] < 0) tops[k] = y
    }

    val pageCount: Int get() = pages.size
    /** Pages shown, the N of "page n / N". */
    val shownCount: Int get() = shown.size

    /** The place of a page from the top, from 0; -1 when it is not shown. */
    fun position(pageIndex: Int): Int = slots.getOrElse(pageIndex) { -1 }

    /** The page at a place from the top. */
    fun pageAt(position: Int): Int = shown[position]
    val maxScroll: Double get() = maxOf(0.0, totalHeight - viewportHeight)

    fun top(pageIndex: Int): Double = tops[pageIndex]
    fun height(pageIndex: Int): Double = pages[pageIndex].height * scale
    fun width(pageIndex: Int): Double = pages[pageIndex].width * scale

    /** Pages that intersect the viewport at `scrollY`, widened by `extra` pages on each side. */
    fun visiblePages(scrollY: Double, extra: Int = 0): List<Int> {
        if (shown.isEmpty()) return emptyList()
        val first = slotAt(scrollY)
        var last = first
        while (last + 1 < shown.size && tops[shown[last + 1]] < scrollY + viewportHeight) last++
        return (maxOf(0, first - extra)..minOf(shown.size - 1, last + extra)).map { shown[it] }
    }

    /** The page shown most, by visible height, at `scrollY`; the first of equals. This is "page n / N". */
    fun currentPage(scrollY: Double): Int {
        var best = shown.firstOrNull() ?: 0
        var bestVisible = -1.0
        for (i in visiblePages(scrollY)) {
            val visible = minOf(tops[i] + height(i), scrollY + viewportHeight) - maxOf(tops[i], scrollY)
            if (visible > bestVisible) { best = i; bestVisible = visible }
        }
        return best
    }

    /** Scroll position that puts the top of a page at the top of the viewport, clamped to the document. */
    fun scrollFor(pageIndex: Int): Double = (tops[pageIndex] - gap).coerceIn(0.0, maxScroll)

    /** Scroll handle position, 0 at the top and 1 at the bottom. */
    fun handleFraction(scrollY: Double): Double = if (maxScroll == 0.0) 0.0 else (scrollY / maxScroll).coerceIn(0.0, 1.0)

    fun scrollForHandle(fraction: Double): Double = fraction.coerceIn(0.0, 1.0) * maxScroll

    /** Width of the document at this zoom: a column per page of a row, each as wide as the widest page, and the gaps. */
    val contentWidth: Double = columns * columnWidth + (columns + 1) * gap

    fun left(pageIndex: Int): Double = lefts[pageIndex]

    /** User space of a page to the page's bitmap pixels at this layout's scale. */
    fun pageMatrix(pageIndex: Int) = pageToPixels(pages[pageIndex].view, pages[pageIndex].rotate.toDouble(), scale)

    /** A point in a page's user space, in document pixels (x from the document's left, y from its top). */
    fun pageToDocument(pageIndex: Int, x: Double, y: Double): DoubleArray {
        val p = apply(pageMatrix(pageIndex), x, y)
        return doubleArrayOf(p[0] + left(pageIndex), p[1] + tops[pageIndex])
    }

    /** The page under a point in document pixels and the point in its user space; null in the gaps. */
    fun documentToPage(x: Double, y: Double): PagePoint? {
        if (shown.isEmpty()) return null
        val row = slotAt(y)
        val i = (row until minOf(row + columns, shown.size)).map { shown[it] }
            .firstOrNull { x >= left(it) && x <= left(it) + width(it) && y >= tops[it] && y <= tops[it] + height(it) } ?: return null
        return documentToPage(x, y, i)
    }

    /** A point in document pixels in the user space of a given page, even outside it (a handle dragged past the page). */
    fun documentToPage(x: Double, y: Double, pageIndex: Int): PagePoint? {
        val inv = invert(pageMatrix(pageIndex)) ?: return null
        val p = apply(inv, x - left(pageIndex), y - tops[pageIndex])
        return PagePoint(pageIndex, p[0], p[1])
    }

    /**
     * Scroll position for a destination: the destination's top edge at the top of the viewport for XYZ, FitH,
     * FitBH and FitR when they give one, otherwise the top of the page.
     */
    fun scrollForDestination(dest: Destination): Double {
        val top = when (dest.view) {
            "XYZ" -> dest.args.getOrNull(1)
            "FitH", "FitBH" -> dest.args.getOrNull(0)
            "FitR" -> dest.args.getOrNull(3)
            else -> null
        } ?: return scrollFor(dest.pageIndex)
        val left = (if (dest.view == "XYZ" || dest.view == "FitR") dest.args.getOrNull(0) else null) ?: pages[dest.pageIndex].view.x0
        return pageToDocument(dest.pageIndex, left, top)[1].coerceIn(0.0, maxScroll)
    }

    /**
     * The text column under a point in document pixels, as a rectangle in document pixels, or null when there is
     * no text near it. Each line of `text` is split where its runs leave a gap wider than the line is tall, so
     * columns that the content stream writes row by row still come apart. Lines that run vertically on screen
     * are left out.
     */
    fun columnAt(text: PageText, docX: Double, docY: Double): Rect? {
        val i = text.pageIndex
        val boxes = ArrayList<Rect>()
        for (line in text.lines) {
            val o = pageToDocument(i, line.origin[0], line.origin[1])
            val e = pageToDocument(i, line.origin[0] + Math.cos(line.angle), line.origin[1] + Math.sin(line.angle))
            if (Math.abs(e[1] - o[1]) > Math.abs(e[0] - o[0])) continue
            val parts = text.range(line.start, line.end).quads.map { q ->
                val b = q.bounds
                rectFromPoints(listOf(pageToDocument(i, b.x0, b.y0), pageToDocument(i, b.x1, b.y1)))
            }.filter { it.y1 > it.y0 }.sortedBy { it.x0 }
            var cur: Rect? = null
            for (r in parts) {
                val c = cur
                cur = if (c != null && r.x0 - c.x1 <= maxOf(c.y1 - c.y0, r.y1 - r.y0)) {
                    Rect(c.x0, minOf(c.y0, r.y0), maxOf(c.x1, r.x1), maxOf(c.y1, r.y1))
                } else {
                    c?.let { boxes.add(it) }
                    r
                }
            }
            cur?.let { boxes.add(it) }
        }
        return textColumnAt(boxes, docX, docY)
    }

    /** The scroll handle is offered for 2 pages or more. */
    val hasScrollHandle: Boolean get() = shown.size >= 2

    /** The first slot of the row at `y`. */
    private fun slotAt(y: Double): Int {
        val rows = (shown.size + columns - 1) / columns
        var lo = 0
        var hi = rows - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (tops[shown[mid * columns]] <= y) lo = mid else hi = mid - 1
        }
        // In the gap below a row, the next row is the first one shown.
        val rowHeight = (lo * columns until minOf(lo * columns + columns, shown.size)).maxOf { height(shown[it]) }
        return (if (lo + 1 < rows && y >= tops[shown[lo * columns]] + rowHeight) lo + 1 else lo) * columns
    }
}

/**
 * The column around a point among line boxes (y down): the line nearest the point, if it is within twice its
 * height, and every line linked to it through neighbours. Two lines are neighbours when their heights differ by
 * at most 25 % (a larger heading stays out), they are on different rows less than a line height apart, and they
 * overlap horizontally by more than half the narrower one.
 */
fun textColumnAt(lines: List<Rect>, x: Double, y: Double): Rect? {
    fun dist(r: Rect) = jsHypot(maxOf(r.x0 - x, 0.0, x - r.x1), maxOf(r.y0 - y, 0.0, y - r.y1))
    val seed = lines.indices.minByOrNull { dist(lines[it]) } ?: return null
    if (dist(lines[seed]) > 2 * (lines[seed].y1 - lines[seed].y0)) return null
    val inColumn = BooleanArray(lines.size)
    inColumn[seed] = true
    val queue = ArrayDeque(listOf(seed))
    while (queue.isNotEmpty()) {
        val a = lines[queue.removeFirst()]
        for (j in lines.indices) {
            if (!inColumn[j] && neighbours(a, lines[j])) {
                inColumn[j] = true
                queue.addLast(j)
            }
        }
    }
    val col = lines.filterIndexed { j, _ -> inColumn[j] }
    return Rect(col.minOf { it.x0 }, col.minOf { it.y0 }, col.maxOf { it.x1 }, col.maxOf { it.y1 })
}

private fun neighbours(a: Rect, b: Rect): Boolean {
    val ha = a.y1 - a.y0
    val hb = b.y1 - b.y0
    if (maxOf(ha, hb) > 1.25 * minOf(ha, hb)) return false
    val gap = maxOf(a.y0, b.y0) - minOf(a.y1, b.y1)
    if (gap > maxOf(ha, hb) || gap < -0.5 * minOf(ha, hb)) return false
    val overlap = minOf(a.x1, b.x1) - maxOf(a.x0, b.x0)
    return overlap > 0.5 * minOf(a.x1 - a.x0, b.x1 - b.x0)
}

/** /Rotate as 0, 90, 180 or 270; a value that is not a multiple of 90 counts as 0, as in pdf.js. */
fun normalizedRotation(rotate: Double): Int = if (rotate % 90 == 0.0) ((rotate.toInt() % 360) + 360) % 360 else 0

/** The page bubble and the page indicator: the page label when the file has labels, otherwise "n / N". */
fun pageIndicator(pageIndex: Int, pageCount: Int, labels: List<String>?): String =
    labels?.getOrNull(pageIndex)?.takeIf { it.isNotEmpty() } ?: "${pageIndex + 1} / $pageCount"

/**
 * Go-to-page input: a page label when the file has labels and one matches exactly, otherwise a page number
 * from 1. Null when it names no page.
 */
fun resolvePageInput(input: String, pageCount: Int, labels: List<String>?): Int? {
    val s = input.trim()
    if (s.isEmpty()) return null
    labels?.indexOf(s)?.takeIf { it >= 0 }?.let { return it }
    val n = s.toIntOrNull() ?: return null
    return (n - 1).takeIf { it in 0 until pageCount }
}
