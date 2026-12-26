package com.pagepatch.core.pixels

import com.pagepatch.core.Color
import com.pagepatch.core.Rect
import com.pagepatch.core.jsHypot
import com.pagepatch.core.model.InkBox
import com.pagepatch.core.model.Point
import com.pagepatch.core.model.Ruling
import com.pagepatch.core.model.jsRound

/**
 * Port of the web editor's rasterGrid.ts: measurements on a rendered page. Pixels are ARGB ints (Android's
 * `Bitmap.getPixels`), rows top first; alpha is ignored, as the reference renders on white.
 */
class Pixels(val data: IntArray, val width: Int, val height: Int)

/** Pixel grid of a rendered page region: `toPage` maps a pixel centre to page coordinates. */
class Region(val img: Pixels, val toPage: (Double, Double) -> DoubleArray)

fun lum(p: Int): Double = 0.299 * ((p shr 16) and 0xff) + 0.587 * ((p shr 8) and 0xff) + 0.114 * (p and 0xff)

private fun histogram(img: Pixels): IntArray {
    val hist = IntArray(256)
    for (p in img.data) hist[jsRound(lum(p)).toInt()]++
    return hist
}

/** Otsu threshold of the region's luminance: ink below, paper and light fills above. */
private fun otsu(img: Pixels): Int {
    val hist = histogram(img)
    val total = img.width.toDouble() * img.height
    var sumAll = 0.0
    for (v in 0 until 256) sumAll += hist[v].toDouble() * v
    var best = 128
    var bestVar = -1.0
    var wB = 0.0
    var sumB = 0.0
    for (t in 0 until 256) {
        wB += hist[t]
        if (wB == 0.0 || wB == total) continue
        sumB += t.toDouble() * hist[t]
        val mB = sumB / wB
        val mF = (sumAll - sumB) / (total - wB)
        val d = mB - mF
        val v = wB * (total - wB) * (d * d)
        if (v > bestVar) {
            bestVar = v
            best = t
        }
    }
    return best
}

private class Group(val lines: MutableList<Int>, var a: Int, var b: Int, var last: Int)

/** A border line as `detectLines` builds it, before thick ones are dropped. */
private class Line(val dir: Char, var pos: Double, var a: Double, var b: Double, var width: Double)

class DetectedLines(val rulings: List<Ruling>, val junctions: List<Point>)

/**
 * Border lines of a scanned table: dark runs at least `minLen` px long (horizontal and vertical opening, gaps up to
 * 2 px bridged), stacked runs joined into one line no thicker than `maxWidth` pt (thicker ones are filled shapes or
 * bold text), then their crossings. Runs from half `minLen` are stacked too, so a word about `minLen` long, whose
 * antialiased rows fall on both sides of it, stays one thick stack instead of thin slices that pass for lines.
 */
fun detectLines(region: Region, minLen: Double, maxWidth: Double = 4.0, checkCancel: () -> Unit = {}): DetectedLines {
    val img = region.img
    val toPage = region.toPage
    val t = otsu(img)
    val dark = BooleanArray(img.width * img.height) { lum(img.data[it]) < t }
    val p0 = toPage(0.0, 0.0)
    val p1 = toPage(1.0, 0.0)
    val ptPerPx = jsHypot(p1[0] - p0[0], p1[1] - p0[1])
    val rulings = ArrayList<Line>()
    for (horiz in listOf(true, false)) {
        val n = if (horiz) img.height else img.width
        val len = if (horiz) img.width else img.height
        fun at(line: Int, k: Int) = dark[if (horiz) line * img.width + k else k * img.width + line]
        val groups = ArrayList<Group>()
        for (line in 0 until n) {
            if (line and 255 == 0) checkCancel()
            var k = 0
            while (k < len) {
                if (!at(line, k)) {
                    k++
                    continue
                }
                var end = k
                var gap = 0
                var j = k
                while (j < len && gap <= 2) {
                    if (at(line, j)) {
                        end = j
                        gap = 0
                    } else gap++
                    j++
                }
                if (end - k + 1 >= minLen / 2) {
                    val g = groups.firstOrNull { x -> x.last == line - 1 && Math.min(x.b, end) - Math.max(x.a, k) > 0.5 * Math.min(x.b - x.a, end - k) }
                    if (g != null) {
                        g.a = Math.min(g.a, k)
                        g.b = Math.max(g.b, end)
                        g.last = line
                        g.lines.add(line)
                    } else groups.add(Group(mutableListOf(line), k, end, line))
                }
                k = end + 1
            }
        }
        for (g in groups.filter { it.b - it.a + 1 >= minLen }) {
            val mid = (g.lines[0] + g.lines[g.lines.size - 1]) / 2.0
            val p = if (horiz) toPage(g.a.toDouble(), mid) else toPage(mid, g.a.toDouble())
            val q = if (horiz) toPage(g.b.toDouble(), mid) else toPage(mid, g.b.toDouble())
            val h = Math.abs(q[0] - p[0]) > Math.abs(q[1] - p[1])
            rulings.add(
                Line(
                    if (h) 'h' else 'v',
                    if (h) (p[1] + q[1]) / 2 else (p[0] + q[0]) / 2,
                    if (h) Math.min(p[0], q[0]) else Math.min(p[1], q[1]),
                    if (h) Math.max(p[0], q[0]) else Math.max(p[1], q[1]),
                    g.lines.size * ptPerPx,
                ),
            )
        }
    }
    // Antialiased edges can split one line into neighbouring runs: join those that overlap.
    val lines = ArrayList<Line>()
    for (r in rulings.sortedWith { p, q -> (p.pos - q.pos).let { if (it < 0) -1 else if (it > 0) 1 else 0 } }) {
        val m = lines.firstOrNull { l -> l.dir == r.dir && Math.abs(l.pos - r.pos) <= Math.max(1.0, (l.width + r.width) / 2) && Math.min(l.b, r.b) > Math.max(l.a, r.a) }
        if (m == null) {
            lines.add(Line(r.dir, r.pos, r.a, r.b, r.width))
            continue
        }
        val lo = Math.min(m.pos - m.width / 2, r.pos - r.width / 2)
        val hi = Math.max(m.pos + m.width / 2, r.pos + r.width / 2)
        m.pos = (lo + hi) / 2
        m.width = hi - lo
        m.a = Math.min(m.a, r.a)
        m.b = Math.max(m.b, r.b)
    }
    val thin = lines.filter { it.width <= maxWidth }
    val junctions = ArrayList<Point>()
    for (h in thin.filter { it.dir == 'h' }) {
        for (v in thin.filter { it.dir == 'v' }) {
            val th = 1 + v.width / 2
            val tv = 1 + h.width / 2
            if (v.pos < h.a - th || v.pos > h.b + th || h.pos < v.a - tv || h.pos > v.b + tv) continue
            if (junctions.none { Math.abs(it.x - v.pos) <= 1 && Math.abs(it.y - h.pos) <= 1 }) junctions.add(Point(v.pos, h.pos))
        }
    }
    return DetectedLines(thin.map { Ruling(it.dir, it.pos, it.a, it.b, it.width) }, junctions)
}

private class Bin(var n: Int, var r: Double, var g: Double, var b: Double)

/** Most frequent colour (4 bits per channel bins, averaged) of the pixels `keep` accepts. */
private fun dominant(img: Pixels, x0: Int = 0, y0: Int = 0, x1: Int = img.width, y1: Int = img.height, keep: (Double) -> Boolean): Color? {
    val bins = LinkedHashMap<Int, Bin>()
    for (y in Math.max(0, y0) until Math.min(img.height, y1)) {
        for (x in Math.max(0, x0) until Math.min(img.width, x1)) {
            val p = img.data[y * img.width + x]
            if (!keep(lum(p))) continue
            val r = (p shr 16) and 0xff
            val g = (p shr 8) and 0xff
            val b = p and 0xff
            val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            val bin = bins.getOrPut(key) { Bin(0, 0.0, 0.0, 0.0) }
            bin.n++
            bin.r += r
            bin.g += g
            bin.b += b
        }
    }
    // The first bin with the largest count, as a stable sort by count gives it.
    var best: Bin? = null
    for (bin in bins.values) if (best == null || bin.n > best.n) best = bin
    val bb = best ?: return null
    return Color("rgb", listOf(bb.r, bb.g, bb.b).map { jsRound(it / bb.n) / 255 })
}

/**
 * Box of the dark pixels in pixel rect `p` (page space) and the height of its tallest run of inked pixel rows, which
 * is one line of text. Null when it has no ink or is mostly dark (a dark fill).
 */
private fun inkBox(region: Region, p: Rect, t: Int): InkBox? {
    val img = region.img
    val toPage = region.toPage
    val x0 = Math.max(0.0, Math.ceil(p.x0) + 1).toInt()
    val y0 = Math.max(0.0, Math.ceil(p.y0) + 1).toInt()
    val x1 = Math.min(img.width.toDouble(), Math.floor(p.x1) - 1).toInt()
    val y1 = Math.min(img.height.toDouble(), Math.floor(p.y1) - 1).toInt()
    var bx0 = Int.MAX_VALUE
    var by0 = Int.MAX_VALUE
    var bx1 = -1
    var by1 = -1
    var n = 0L
    var run = 0
    var tallest = 0
    var tallestEnd = 0
    val counts = ArrayList<Int>()
    for (y in y0 until y1) {
        var inked = 0
        for (x in x0 until x1) {
            if (lum(img.data[y * img.width + x]) >= t) continue
            inked++
            n++
            bx0 = Math.min(bx0, x)
            by0 = Math.min(by0, y)
            bx1 = Math.max(bx1, x)
            by1 = Math.max(by1, y)
        }
        counts.add(inked)
        run = if (inked != 0) run + 1 else 0
        if (run > tallest) {
            tallest = run
            tallestEnd = y
        }
    }
    if (n == 0L || n > 0.5 * (x1 - x0) * (y1 - y0)) return null
    // Baseline of the tallest line: the row in its lower half after which the ink drops the most. Most glyphs end
    // there and only descenders (and tails like Q's) hang below, even when they are dense.
    val rows = counts.subList(tallestEnd - y0 - tallest + 1, tallestEnd - y0 + 1)
    fun drop(i: Int) = rows[i] - (rows.getOrNull(i + 1) ?: 0)
    var base = rows.size - 1
    for (i in rows.size / 2 until rows.size) if (drop(i) > drop(base)) base = i
    val a = toPage(bx0 - 0.5, by0 - 0.5)
    val b = toPage(bx1 + 0.5, by1 + 0.5)
    val q0 = toPage(0.0, 0.0)
    val q1 = toPage(0.0, 1.0)
    val ptPerPx = jsHypot(q1[0] - q0[0], q1[1] - q0[1])
    return InkBox(Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[0], b[0]), Math.max(a[1], b[1]), tallest * ptPerPx, (base + 1) * ptPerPx)
}

class Look(val paper: Color, val ink: Color?, val fills: List<List<Color?>>, val inkBoxes: List<List<InkBox?>>)

/**
 * Colours of a scanned table: paper (most common light colour), ink (most common dark colour), the background of each
 * cell interior (`cells[row][col]`, null for covered cells or where it is paper) and the box of its ink (null for
 * covered or empty cells). `toPx` maps a page rectangle to the region's pixels.
 */
fun measureLook(region: Region, toPx: (Rect) -> Rect, cells: List<List<Rect?>>, checkCancel: () -> Unit = {}): Look? {
    val img = region.img
    val t = otsu(img)
    val paper = dominant(img) { it >= t } ?: return null
    val ink = dominant(img) { it < t }
    fun near(a: Color, b: Color) = a.values.indices.all { Math.abs(a.values[it] - b.values[it]) <= 10.0 / 255 }
    val fills = cells.map { row ->
        row.map { r ->
            checkCancel()
            if (r == null) null
            else {
                val p = toPx(r)
                // Pixels x >= p.x0 && x < p.x1 (and the same for y), with fractional bounds.
                val c = dominant(img, Math.ceil(p.x0).toInt(), Math.ceil(p.y0).toInt(), Math.ceil(p.x1).toInt(), Math.ceil(p.y1).toInt()) { it >= t }
                if (c != null && !near(c, paper)) c else null
            }
        }
    }
    val inkBoxes = cells.map { row -> row.map { r -> r?.let { inkBox(region, toPx(it), t) } } }
    return Look(paper, ink, fills, inkBoxes)
}

/** Luminance below which a scanned page's pixel is ink; null when the page has no clear ink. */
fun pageInkThreshold(img: Pixels): Double? {
    // A page is mostly paper, which skews Otsu towards the darkest ink; halfway between paper (median) and ink (1st percentile) instead.
    val hist = histogram(img)
    fun quantile(q: Double): Int {
        var acc = 0.0
        for (i in 0 until 256) {
            acc += hist[i]
            if (acc >= q * img.width * img.height) return i
        }
        return -1
    }
    val ink = quantile(0.01)
    val paperLum = quantile(0.5)
    return if (paperLum - ink < 40) null else (ink + paperLum) / 2.0
}

/**
 * The rotation in degrees (counter-clockwise as seen, as deskewPage takes it) that makes a scanned page's ink rows
 * level: the angle whose projection profile is sharpest (largest sum of squared row counts), searched over ±15°.
 * null when the page has no clear ink.
 */
fun detectSkew(img: Pixels, checkCancel: () -> Unit = {}): Double? {
    val t = pageInkThreshold(img) ?: return null
    val w = img.width
    val h = img.height
    var total = 0
    for (p in img.data) if (lum(p) < t) total++
    if (total < 100) return null
    val step = Math.max(1, Math.ceil(total / 200_000.0).toInt())
    val xs = IntArray(total / step + 1)
    val ys = IntArray(total / step + 1)
    var count = 0
    var k = 0
    for (y in 0 until h) for (x in 0 until w) if (lum(img.data[y * w + x]) < t && k++ % step == 0) {
        xs[count] = x
        ys[count] = y
        count++
    }
    val bins = IntArray(w + h + 2)
    // Pixel rows run down, so a row tilted by `a` as seen (counter-clockwise) is level in y·cos a + x·sin a.
    fun score(deg: Double): Double {
        checkCancel()
        val a = (deg * Math.PI) / 180
        val c = StrictMath.cos(a)
        val s = StrictMath.sin(a)
        bins.fill(0)
        for (i in 0 until count) {
            // The reference's Int32Array ignores writes past its end (w + h + 2 bins, too few for tilted far corners): so do we.
            val b = (jsRound(ys[i] * c + xs[i] * s) + w).toInt()
            if (b >= 0 && b < bins.size) bins[b]++
        }
        var sum = 0.0
        for (n in bins) sum += n.toDouble() * n
        return sum
    }
    fun best(from: Double, to: Double, by: Double): Double {
        var arg = 0.0
        var max = -1.0
        var d = from
        while (d <= to + 1e-9) {
            val v = score(d)
            if (v > max) {
                max = v
                arg = d
            }
            d += by
        }
        return arg
    }
    val coarse = best(-15.0, 15.0, 0.5)
    val tilt = best(coarse - 0.5, coarse + 0.5, 0.05)
    return jsRound(-tilt * 100) / 100 + 0.0
}

class ScanLine(val y0: Double, val y1: Double)
class ScanLayout(val lines: List<ScanLine>, val paper: Color)

/**
 * Ink rows of a scanned page: runs of pixel rows with ink, joined across gaps under 1 pt, in page coordinates, top
 * first; plus the paper colour.
 */
fun scanLayout(region: Region, pxPerPt: Double): ScanLayout? {
    val img = region.img
    val t = pageInkThreshold(img) ?: return ScanLayout(emptyList(), dominant(img) { true }!!)
    val minInk = Math.max(3.0, img.width * 0.002)
    val runs = ArrayList<IntArray>()
    for (y in 0 until img.height) {
        var n = 0
        for (x in 0 until img.width) if (lum(img.data[y * img.width + x]) < t) n++
        if (n < minInk) continue
        val last = runs.lastOrNull()
        if (last != null && y - last[1] <= pxPerPt) last[1] = y else runs.add(intArrayOf(y, y))
    }
    val paper = dominant(img) { it >= t } ?: return null
    fun yAt(py: Double) = region.toPage(0.0, py)[1]
    return ScanLayout(runs.map { (a, b) -> ScanLine(yAt(b + 0.5), yAt(a - 0.5)) }, paper)
}
