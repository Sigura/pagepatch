package com.pagepatch.core.model

import com.pagepatch.core.Color
import com.pagepatch.core.Rect
import com.pagepatch.core.rectFromPoints

/** Port of model/tables.ts. */
class TableInternal(
    val table: Table,
    /** Ruling lines and cell fills, removed when the table is regenerated. */
    val paths: List<PathItem>,
    /** Text of each cell as one box, keyed by `row,col`. */
    val cellBoxes: LinkedHashMap<String, BoxInternal>,
    val runs: List<RunInternal>,
    /** Images that lie inside a cell, keyed by `row,col` like `cellBoxes`. */
    val cellImages: LinkedHashMap<String, List<ImageItem>>,
)

private class Line(
    override val dir: Char,
    override val pos: Double,
    override val a: Double,
    override val b: Double,
    val path: PathItem,
    override val width: Double,
    override val color: Color,
) : PatternLine

private class Fill(val rect: Rect, val path: PathItem)

private const val TOL = 2.0
private const val MAX_RULE = 3.0

private fun center(r: Rect) = doubleArrayOf((r.x0 + r.x1) / 2, (r.y0 + r.y1) / 2)
private fun inside(r: Rect, x: Double, y: Double, tol: Double = 0.0) = x >= r.x0 - tol && x <= r.x1 + tol && y >= r.y0 - tol && y <= r.y1 + tol
private fun inside(r: Rect, p: DoubleArray) = inside(r, p[0], p[1])

/** Filled path that is one axis-aligned rectangle (re, or m/l/h without curves). */
private fun fillRect(p: PathItem): Rect? {
    if (p.curves) return null
    if (p.rects.size == 1) return p.rects[0]
    if (p.rects.isNotEmpty() || p.segments.size < 3 || p.segments.size > 5) return null
    if (!p.segments.all { Math.abs(it.x0 - it.x1) < 0.01 || Math.abs(it.y0 - it.y1) < 0.01 }) return null
    return rectFromPoints(p.segments.flatMap { listOf(doubleArrayOf(it.x0, it.y0), doubleArrayOf(it.x1, it.y1)) })
}

private class Collected(val lines: List<Line>, val fills: List<Fill>)

private fun collectLines(paths: List<PathItem>): Collected {
    val lines = ArrayList<Line>()
    val fills = ArrayList<Fill>()
    for (p in paths) {
        if (p.paint == "stroke" || p.paint == "fillStroke") {
            for (s in p.segments) {
                if (Math.abs(s.y0 - s.y1) < 0.5 && Math.abs(s.x1 - s.x0) > 4) {
                    lines.add(Line('h', (s.y0 + s.y1) / 2, Math.min(s.x0, s.x1), Math.max(s.x0, s.x1), p, p.lineWidth, plainColor(p.stroke)))
                } else if (Math.abs(s.x0 - s.x1) < 0.5 && Math.abs(s.y1 - s.y0) > 4) {
                    lines.add(Line('v', (s.x0 + s.x1) / 2, Math.min(s.y0, s.y1), Math.max(s.y0, s.y1), p, p.lineWidth, plainColor(p.stroke)))
                }
            }
        }
        if (p.paint == "fill" || p.paint == "fillStroke") {
            val r = fillRect(p) ?: continue
            val w = r.x1 - r.x0
            val h = r.y1 - r.y0
            // Thin filled rectangles are ruling lines drawn as fills.
            if (h <= MAX_RULE && w > 4) lines.add(Line('h', (r.y0 + r.y1) / 2, r.x0, r.x1, p, h, plainColor(p.fill)))
            else if (w <= MAX_RULE && h > 4) lines.add(Line('v', (r.x0 + r.x1) / 2, r.y0, r.y1, p, w, plainColor(p.fill)))
            else if (p.paint == "fill") fills.add(Fill(r, p))
        }
    }
    return Collected(lines, fills)
}

private fun cluster(values: List<Double>, tol: Double): List<Double> {
    val sorted = values.sortedWith { a, b -> jsCmp(a - b) }
    val out = ArrayList<MutableList<Double>>()
    for (v in sorted) {
        val last = out.lastOrNull()
        if (last != null && v - last[last.size - 1] <= tol) last.add(v) else out.add(arrayListOf(v))
    }
    return out.map { g -> g.fold(0.0) { s, v -> s + v } / g.size }
}

private fun components(lines: List<Line>): List<List<Line>> {
    val parent = IntArray(lines.size) { it }
    fun find(i: Int): Int {
        if (parent[i] == i) return i
        parent[i] = find(parent[i])
        return parent[i]
    }
    for (i in lines.indices) {
        for (j in i + 1 until lines.size) {
            val a = lines[i]
            val b = lines[j]
            val touch = if (a.dir == b.dir) {
                Math.abs(a.pos - b.pos) <= TOL && a.a <= b.b + TOL && b.a <= a.b + TOL
            } else {
                val h = if (a.dir == 'h') a else b
                val v = if (a.dir == 'h') b else a
                v.pos >= h.a - TOL && v.pos <= h.b + TOL && h.pos >= v.a - TOL && h.pos <= v.b + TOL
            }
            if (touch) {
                val fi = find(i)
                parent[fi] = find(j)
            }
        }
    }
    val groups = LinkedHashMap<Int, MutableList<Line>>()
    lines.forEachIndexed { i, l -> groups.getOrPut(find(i)) { ArrayList() }.add(l) }
    return groups.values.toList()
}

private class Built(val table: Table, val cellBoxes: LinkedHashMap<String, BoxInternal>, val cellImages: LinkedHashMap<String, List<ImageItem>>, val runs: List<RunInternal>)

/**
 * Assigns runs to cells and builds the public table from a grid (ys top→bottom, xs left→right).
 * With a setup, merged cells take the runs of their whole area and the covered cells stay empty.
 */
private fun buildTable(
    id: String,
    pageIndex: Int,
    ys: List<Double>,
    xs: List<Double>,
    runs: List<RunInternal>,
    fills: List<Fill>,
    border: BorderStyle?,
    confidence: Double,
    setup: TableSetup? = null,
    proposed: List<CellSpan> = emptyList(),
    images: List<ImageItem> = emptyList(),
): Built {
    val bbox = Rect(xs[0], ys[ys.size - 1], xs[xs.size - 1], ys[0])
    val taken = runs.filter { inside(bbox, center(it.bbox)) }
    val cellBoxes = LinkedHashMap<String, BoxInternal>()
    val cellImages = LinkedHashMap<String, List<ImageItem>>()
    val cells = ArrayList<Cell>()
    val spans = setup?.spans ?: proposed
    for (r in 0 until ys.size - 1) {
        for (c in 0 until xs.size - 1) {
            val own = Rect(xs[c], ys[r + 1], xs[c + 1], ys[r])
            val span = cellAnchor(spans, r, c)
            if (span.row != r || span.col != c) {
                cells.add(Cell(r, c, own, "", emptyList(), null, covered = true))
                continue
            }
            val merged = span.rowSpan > 1 || span.colSpan > 1
            val cb = if (merged) Rect(xs[c], ys[r + span.rowSpan], xs[c + span.colSpan], ys[r]) else own
            val inCell = taken.filter { run ->
                val (x, y) = center(run.bbox).let { it[0] to it[1] }
                x >= cb.x0 && x < cb.x1 && y > cb.y0 && y <= cb.y1
            }
            val lines = groupLines(inCell).sortedWith { a, b -> jsCmp(b.baseline - a.baseline) }
            val box = if (lines.isNotEmpty()) toBox(lines) else null
            if (box != null) cellBoxes["$r,$c"] = box
            // Only images that fit in the cell belong to it; a picture behind the whole table does not.
            val imgs = images.filter { it.bbox.x0 >= cb.x0 - 1 && it.bbox.x1 <= cb.x1 + 1 && it.bbox.y0 >= cb.y0 - 1 && it.bbox.y1 <= cb.y1 + 1 }
            if (imgs.isNotEmpty()) cellImages["$r,$c"] = imgs
            val fill = fills.firstOrNull { inside(it.rect, center(cb)) }
            val ink = if (setup?.origin == "raster") setup.raster?.inkBoxes?.getOrNull(r)?.getOrNull(c) else null
            val fit = if (imgs.isNotEmpty()) imageFit(cb, imgs.map { it.bbox }) else if (ink != null) inkFit(cb, ink) else null
            cells.add(
                Cell(
                    r, c, cb, box?.text ?: "", box?.runs?.map { it.id } ?: emptyList(), fill?.let { plainColor(it.path.fill) },
                    rowSpan = if (merged) span.rowSpan else null,
                    colSpan = if (merged) span.colSpan else null,
                    runBoxes = box?.runs?.map { it.bbox },
                    images = fit?.first,
                    minSize = fit?.second,
                ),
            )
        }
    }
    val table = Table(
        id = id,
        pageIndex = pageIndex,
        bbox = bbox,
        rows = ys.dropLast(1).mapIndexed { i, y -> Row(i, ys[i + 1], y) },
        cols = xs.dropLast(1).mapIndexed { i, x -> Col(i, x, xs[i + 1]) },
        cells = cells,
        borderStyle = border,
        bordered = border != null,
        confidence = confidence,
        setup = setup,
    )
    return Built(table, cellBoxes, cellImages, cellBoxes.values.flatMap { it.runs })
}

private const val IMAGE_CLEARANCE = 2.0

/** Scanned cells are redrawn as crops anchored at their top-left corner: the smallest cell that still shows all the ink, with the same clearance as images. */
private fun inkFit(cell: Rect, ink: InkBox): Pair<List<Rect>?, MinSize> {
    val padX = Math.max(0.0, Math.min(IMAGE_CLEARANCE, cell.x1 - ink.x1))
    val padY = Math.max(0.0, Math.min(IMAGE_CLEARANCE, ink.y0 - cell.y0))
    return null to MinSize(ink.x1 - cell.x0 + padX, cell.y1 - ink.y0 + padY)
}

/** Image boxes of a cell and the smallest cell that holds them, with up to 2 pt clearance (less if the original had less). */
private fun imageFit(cell: Rect, boxes: List<Rect>): Pair<List<Rect>?, MinSize> {
    val u = Rect(
        boxes.fold(Double.POSITIVE_INFINITY) { m, b -> Math.min(m, b.x0) }, boxes.fold(Double.POSITIVE_INFINITY) { m, b -> Math.min(m, b.y0) },
        boxes.fold(Double.NEGATIVE_INFINITY) { m, b -> Math.max(m, b.x1) }, boxes.fold(Double.NEGATIVE_INFINITY) { m, b -> Math.max(m, b.y1) },
    )
    val padX = Math.max(0.0, Math.min(Math.min(IMAGE_CLEARANCE, u.x0 - cell.x0), cell.x1 - u.x1))
    val padY = Math.max(0.0, Math.min(Math.min(IMAGE_CLEARANCE, u.y0 - cell.y0), cell.y1 - u.y1))
    return boxes to MinSize(u.x1 - u.x0 + 2 * padX, u.y1 - u.y0 + 2 * padY)
}

/** Merges where an inner vertical border is not drawn (e.g. a "Total" row): runs of cells in a row joined by undrawn edges. */
private fun proposeSpans(vs: List<Line>, ys: List<Double>, xs: List<Double>): List<CellSpan> {
    val out = ArrayList<CellSpan>()
    fun drawn(x: Double, y0: Double, y1: Double) = vs.any { Math.abs(it.pos - x) <= TOL && Math.min(it.b, y1) - Math.max(it.a, y0) >= 0.5 * (y1 - y0) }
    for (r in 0 until ys.size - 1) {
        var c = 0
        while (c < xs.size - 1) {
            var e = c + 1
            while (e < xs.size - 1 && !drawn(xs[e], ys[r + 1], ys[r])) e++
            if (e - c > 1) out.add(CellSpan(r, c, 1, e - c))
            c = e
        }
    }
    return out
}

/** Row lines (top→bottom) and column lines of a setup: the mean of each vertex row / column. */
private fun setupGrid(s: TableSetup): Pair<List<Double>, List<Double>> {
    fun mean(v: List<Double>) = v.fold(0.0) { a, b -> a + b } / v.size
    return s.vertices.map { row -> mean(row.map { it.y }) } to s.vertices[0].indices.map { c -> mean(s.vertices.map { it[c].x }) }
}

/** Drawn border segments of the page, for the table setup's band check. */
fun pageRulings(paths: List<PathItem>): List<Ruling> = collectLines(paths).lines.map { Ruling(it.dir, it.pos, it.a, it.b, it.width) }

/** Points where a horizontal and a vertical ruling meet or touch (cross, tee, corner), merged within 1 pt. */
fun pageJunctions(rulings: List<Ruling>): List<Point> {
    val hs = rulings.filter { it.dir == 'h' }
    val vs = rulings.filter { it.dir == 'v' }
    val out = ArrayList<Point>()
    for (h in hs) {
        for (v in vs) {
            // A ruling's ends reach half the other's width past its centre line, e.g. butt-capped corners.
            val th = TOL + v.width / 2
            val tv = TOL + h.width / 2
            if (v.pos < h.a - th || v.pos > h.b + th || h.pos < v.a - tv || h.pos > v.b + tv) continue
            if (!out.any { Math.abs(it.x - v.pos) <= 1 && Math.abs(it.y - h.pos) <= 1 }) out.add(Point(v.pos, h.pos))
        }
    }
    return out
}

/**
 * Bordered tables: connected sets of horizontal and vertical ruling lines that form a grid of at
 * least two cells. Rows and columns come from the distinct line positions; merged cells are not
 * detected. `defs` (defineTable) replace a detected table with the same id or define a new one.
 * `stored` (models saved in /PieceInfo) apply to the detected table they overlap most, unless a def
 * redefines that table; their saved pattern is used as is.
 */
fun detectTables(
    pageIndex: Int,
    paths: List<PathItem>,
    runs: List<RunInternal>,
    defsIn: List<TableDefinition> = emptyList(),
    stored: List<StoredTable> = emptyList(),
    images: List<ImageItem> = emptyList(),
): List<TableInternal> {
    var defs = defsIn
    val collected = collectLines(paths)
    val fills = collected.fills
    val out = ArrayList<TableInternal>()
    val unusedStored = LinkedHashSet(stored)
    fun overlap(a: Rect, b: Rect) =
        Math.max(0.0, Math.min(a.x1, b.x1) - Math.max(a.x0, b.x0)) * Math.max(0.0, Math.min(a.y1, b.y1) - Math.max(a.y0, b.y0))
    fun storedFor(bbox: Rect): StoredTable? {
        var best: StoredTable? = null
        for (st in unusedStored) if (overlap(st.bbox, bbox) > 0 && (best == null || overlap(st.bbox, bbox) > overlap(best.bbox, bbox))) best = st
        if (best != null) unusedStored.remove(best)
        return best
    }
    for (comp in components(collected.lines)) {
        val hs = comp.filter { it.dir == 'h' }
        val vs = comp.filter { it.dir == 'v' }
        if (hs.isEmpty() || vs.isEmpty()) continue
        val ys = cluster(hs.map { it.pos }, TOL).reversed()
        val xs = cluster(vs.map { it.pos }, TOL)
        if (ys.size < 2 || xs.size < 2 || (ys.size - 1) * (xs.size - 1) < 2) continue
        val bbox = Rect(xs[0], ys[ys.size - 1], xs[xs.size - 1], ys[0])
        // Share of grid boundaries that are actually drawn across the full table span.
        fun spans(set: List<Line>, pos: Double, from: Double, to: Double): Boolean {
            val segs = set.filter { Math.abs(it.pos - pos) <= TOL }.sortedWith { a, b -> jsCmp(a.a - b.a) }
            var reach = from
            for (s in segs) if (s.a <= reach + TOL) reach = Math.max(reach, s.b)
            return reach >= to - TOL
        }
        val drawn = ys.count { spans(hs, it, bbox.x0, bbox.x1) } + xs.count { spans(vs, it, bbox.y0, bbox.y1) }
        val confidence = jsRound((drawn.toDouble() / (ys.size + xs.size)) * 100) / 100
        val tableFills = fills.filter { it.rect.x0 >= bbox.x0 - TOL && it.rect.x1 <= bbox.x1 + TOL && it.rect.y0 >= bbox.y0 - TOL && it.rect.y1 <= bbox.y1 + TOL }
        val border = BorderStyle(hs[0].width, hs[0].color)
        val id = "t-p$pageIndex-${out.size}"
        val st = storedFor(bbox)
        val def = defs.firstOrNull { it.tableId == id } ?: st?.let { TableDefinition(id, it.setup) }
        val (gys, gxs) = if (def != null) setupGrid(def) else ys to xs
        val proposed = if (def != null) emptyList() else proposeSpans(vs, ys, xs)
        val built = buildTable(id, pageIndex, gys, gxs, runs, tableFills, border, if (def != null) 1.0 else confidence, def?.plain(), proposed, images)
        val mesh = if (def != null) Mesh(def.vertices, def.spans) else gridMesh(gys, gxs, proposed, pageJunctions(pageRulings(comp.map { it.path })))
        val keepStored = st?.pattern != null && !defs.any { it.tableId == id }
        built.table.pattern = if (keepStored) st!!.pattern else extractPattern(comp, built.table, mesh, gys, gxs, def?.borderWidth ?: border.width, headerRowsOf(built.table))
        val tablePaths = LinkedHashSet<PathItem>().apply { comp.forEach { add(it.path) }; tableFills.forEach { add(it.path) } }
        out.add(TableInternal(built.table, tablePaths.toList(), built.cellBoxes, built.runs, built.cellImages))
    }
    for (st in unusedStored) if (!defs.any { it.tableId == st.tableId }) defs = defs + TableDefinition(st.tableId, st.setup)
    for (d in defs) {
        if (out.any { it.table.id == d.tableId }) continue
        val (ys, xs) = setupGrid(d)
        val built = buildTable(d.tableId, pageIndex, ys, xs, runs, emptyList(), null, 1.0, d.plain(), emptyList(), images)
        out.add(TableInternal(built.table, emptyList(), built.cellBoxes, built.runs, built.cellImages))
    }
    // A run belongs to one table only (the first that claims it); so does an image.
    val claimed = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RunInternal, Boolean>())
    val claimedImages = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<ImageItem, Boolean>())
    return out.filter { t ->
        if (t.runs.any { it in claimed }) return@filter false
        claimed.addAll(t.runs)
        for ((key, list) in t.cellImages.entries.toList()) {
            val free = list.filter { it !in claimedImages }
            claimedImages.addAll(free)
            if (free.isNotEmpty()) t.cellImages[key] = free else t.cellImages.remove(key)
        }
        true
    }
}
