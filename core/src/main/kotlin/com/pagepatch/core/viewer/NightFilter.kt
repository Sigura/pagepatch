package com.pagepatch.core.viewer

import com.pagepatch.core.Matrix
import com.pagepatch.core.Rect
import com.pagepatch.core.apply
import com.pagepatch.core.model.FontCache
import com.pagepatch.core.model.interpretPage
import com.pagepatch.core.model.pageContentBytes
import com.pagepatch.core.mul
import com.pagepatch.core.pdf.PdfBool
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfRawStream

/**
 * User space to the pixels of a page rendered at `scale` pixels per point: the page's view rectangle, turned
 * clockwise by `rotate` (a multiple of 90; anything else counts as 0), with the origin at the top left. This is
 * pdf.js's PageViewport, and the matrix to hand to PdfRenderer so its bitmap and these coordinates agree.
 */
fun pageToPixels(view: Rect, rotate: Double, scale: Double): Matrix {
    val m = when (normalizedRotation(rotate)) {
        90 -> doubleArrayOf(0.0, 1.0, 1.0, 0.0, -view.y0, -view.x0)
        180 -> doubleArrayOf(-1.0, 0.0, 0.0, 1.0, view.x1, -view.y0)
        270 -> doubleArrayOf(0.0, -1.0, -1.0, 0.0, view.y1, view.x1)
        else -> doubleArrayOf(1.0, 0.0, 0.0, -1.0, -view.x0, view.y1)
    }
    return mul(m, doubleArrayOf(scale, 0.0, 0.0, scale, 0.0, 0.0))
}

/**
 * Where the page paints images, as quads in user space (each image's unit square under its CTM). Stencil
 * masks (/ImageMask true) are left out: they paint in the fill colour, like text, so night reading flips them.
 * Inline images count as images whatever their kind, since the interpreter does not keep their parameters.
 */
fun imageAreas(doc: PdfDocument, pageIndex: Int, fonts: FontCache, checkCancel: () -> Unit = {}): List<Quad> {
    val page = doc.page(pageIndex)
    val interp = interpretPage(doc.context, pageIndex, pageContentBytes(page), page.node.resources(), fonts, checkCancel)
    return interp.images.filter { img ->
        val dict: PdfDict? = img.ref?.let { (doc.context.lookup(it) as? PdfRawStream)?.dict }
        dict?.lookup("ImageMask") != PdfBool.TRUE
    }.map { img ->
        val m = img.ctm
        Quad(apply(m, 0.0, 0.0) + apply(m, 1.0, 0.0) + apply(m, 1.0, 1.0) + apply(m, 0.0, 1.0))
    }
}

/**
 * Night reading on an ARGB bitmap of the page, in place: every pixel whose centre lies outside all image
 * areas has its red, green and blue inverted; pixels of images keep their colours. Alpha is kept.
 */
fun applyNightFilter(pixels: IntArray, width: Int, height: Int, areas: List<Quad>, toPixels: Matrix, checkCancel: () -> Unit = {}) {
    require(pixels.size >= width * height) { "pixels holds ${pixels.size} values for a $width×$height bitmap" }
    val polys = areas.map { q -> (0 until 4).map { apply(toPixels, q.points[2 * it], q.points[2 * it + 1]) }.reduce { a, b -> a + b } }
    val spans = ArrayList<DoubleArray>()
    for (y in 0 until height) {
        if (y % 64 == 0) checkCancel()
        val cy = y + 0.5
        spans.clear()
        for (p in polys) span(p, cy)?.let(spans::add)
        val row = y * width
        for (x in 0 until width) {
            val cx = x + 0.5
            if (spans.any { cx >= it[0] && cx <= it[1] }) continue
            pixels[row + x] = pixels[row + x] xor 0x00ffffff
        }
    }
}

/** The x range where the horizontal line at `y` crosses a convex quad (x0, y0, ... x3, y3); null if it misses. */
private fun span(p: DoubleArray, y: Double): DoubleArray? {
    var lo = Double.POSITIVE_INFINITY
    var hi = Double.NEGATIVE_INFINITY
    for (i in 0 until 4) {
        val ax = p[2 * i]
        val ay = p[2 * i + 1]
        val bx = p[(2 * i + 2) % 8]
        val by = p[(2 * i + 3) % 8]
        if ((y < ay && y < by) || (y > ay && y > by)) continue
        if (ay == by) {
            lo = minOf(lo, ax, bx); hi = maxOf(hi, ax, bx)
        } else {
            val x = ax + (y - ay) / (by - ay) * (bx - ax)
            lo = minOf(lo, x); hi = maxOf(hi, x)
        }
    }
    return if (lo <= hi) doubleArrayOf(lo, hi) else null
}
