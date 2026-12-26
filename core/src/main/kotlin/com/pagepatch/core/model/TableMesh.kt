package com.pagepatch.core.model

import com.pagepatch.core.Color
import com.pagepatch.core.Rect
import com.pagepatch.core.json.Json

/** The parts of shared/tableMesh.ts the read engine uses: setup types, mesh helpers, edge roles and junction types. */
data class MeshVertex(var x: Double, var y: Double, var snapped: Boolean) {
    fun toJson() = Json.obj("x" to num(x), "y" to num(y), "snapped" to Json.Bool(snapped))
}

data class CellSpan(val row: Int, val col: Int, val rowSpan: Int, val colSpan: Int) {
    fun toJson() = Json.obj("row" to num(row), "col" to num(col), "rowSpan" to num(rowSpan), "colSpan" to num(colSpan))
}

class InkBox(val x0: Double, val y0: Double, val x1: Double, val y1: Double, val line: Double, val ascent: Double) {
    fun toJson() = Json.obj("x0" to num(x0), "y0" to num(y0), "x1" to num(x1), "y1" to num(y1), "line" to num(line), "ascent" to num(ascent))
}

/**
 * Colours of a scanned table. `keys`: the order its keys were set in (an op's JSON, or a copy that added keys), which
 * the JSON keeps as a JS object would; null = the schema's order.
 */
class RasterLook(val paper: Color, val ink: Color?, val fills: List<List<Color?>>?, val inkBoxes: List<List<InkBox?>>?, val keys: List<String>? = null) {
    fun toJson(): Json {
        val all = linkedMapOf(
            "paper" to paper.toJson(), "ink" to ink?.toJson(),
            "fills" to fills?.let { f -> Json.Arr(f.map { row -> Json.Arr(row.map { it.toJsonOrNull() }) }) },
            "inkBoxes" to inkBoxes?.let { f -> Json.Arr(f.map { row -> Json.Arr(row.map { it?.toJson() ?: Json.Null }) }) },
        )
        return orderedObj(all, keys)
    }

    /** `{ ...this, fills, ...(inkBoxes && { inkBoxes }) }`. */
    fun with(fills: List<List<Color?>>, inkBoxes: List<List<InkBox?>>?): RasterLook {
        val order = (keys ?: listOfNotNull("paper", ink?.let { "ink" }, this.fills?.let { "fills" }, this.inkBoxes?.let { "inkBoxes" })).toMutableList()
        if ("fills" !in order) order.add("fills")
        if (inkBoxes != null && "inkBoxes" !in order) order.add("inkBoxes")
        return RasterLook(paper, ink, fills, inkBoxes ?: this.inkBoxes, order)
    }
}

/** An object with `all`'s non-null entries, in `keys` order first (when given), then the rest in `all`'s order. */
internal fun orderedObj(all: LinkedHashMap<String, Json?>, keys: List<String>?): Json {
    val order = (keys.orEmpty() + all.keys).distinct()
    return Json.obj(*order.map { it to all[it] }.toTypedArray())
}

/** Confirmed table setup; `vertices` is (rows+1) × (cols+1), top row first. `origin`: vector, raster or mixed. */
open class TableSetup(
    val vertices: List<List<MeshVertex>>,
    val spans: List<CellSpan>,
    val borderWidth: Double,
    val headerRows: Int,
    val origin: String,
    val raster: RasterLook? = null,
    /** Key order of the JSON it came from (a defineTable op keeps its own), null = the schema's order. */
    val keys: List<String>? = null,
) {
    fun toJson() = orderedObj(
        linkedMapOf(
            "vertices" to Json.Arr(vertices.map { row -> Json.Arr(row.map { it.toJson() }) }),
            "spans" to Json.Arr(spans.map { it.toJson() }), "borderWidth" to num(borderWidth), "headerRows" to num(headerRows),
            "origin" to Json.Str(origin), "raster" to raster?.toJson(),
        ),
        keys,
    )

    fun plain() = TableSetup(vertices, spans, borderWidth, headerRows, origin, raster, keys)
}

/** A defineTable setup for one table. */
class TableDefinition(val tableId: String, s: TableSetup) : TableSetup(s.vertices, s.spans, s.borderWidth, s.headerRows, s.origin, s.raster, s.keys)

class StoredTable(val tableId: String, val bbox: Rect, val setup: TableSetup, val pattern: TablePattern?)

class Mesh(val vertices: List<List<MeshVertex>>, val spans: List<CellSpan>)

private fun meshRows(m: Mesh) = m.vertices.size - 1
private fun meshCols(m: Mesh) = m.vertices[0].size - 1

private fun spanAt(spans: List<CellSpan>, row: Int, col: Int) =
    spans.firstOrNull { row >= it.row && row < it.row + it.rowSpan && col >= it.col && col < it.col + it.colSpan }

/** Anchor (top-left cell) of the merged cell containing cell row,col. */
fun cellAnchor(spans: List<CellSpan>, row: Int, col: Int): CellSpan = spanAt(spans, row, col) ?: CellSpan(row, col, 1, 1)

private fun hInterior(m: Mesh, row: Int, col: Int) = m.spans.any { row > it.row && row < it.row + it.rowSpan && col >= it.col && col < it.col + it.colSpan }
private fun vInterior(m: Mesh, row: Int, col: Int) = m.spans.any { col > it.col && col < it.col + it.colSpan && row >= it.row && row < it.row + it.rowSpan }

private class Incident(val up: Boolean, val down: Boolean, val left: Boolean, val right: Boolean) {
    val n get() = listOf(up, down, left, right).count { it }
}

private fun incident(m: Mesh, r: Int, c: Int) = Incident(
    up = r > 0 && !vInterior(m, r - 1, c),
    down = r < meshRows(m) && !vInterior(m, r, c),
    left = c > 0 && !hInterior(m, r, c - 1),
    right = c < meshCols(m) && !hInterior(m, r, c),
)

/** A vertex is a handle only where edges meet at a corner, tee or cross; straight runs and merged interiors hide it. */
fun vertexVisible(m: Mesh, r: Int, c: Int): Boolean {
    val e = incident(m, r, c)
    val n = e.n
    return n >= 3 || (n == 2 && !(e.up && e.down) && !(e.left && e.right))
}

private fun lerpY(a: MeshVertex, b: MeshVertex, x: Double) = if (Math.abs(b.x - a.x) < 1e-9) a.y else a.y + ((b.y - a.y) * (x - a.x)) / (b.x - a.x)
private fun lerpX(a: MeshVertex, b: MeshVertex, y: Double) = if (Math.abs(b.y - a.y) < 1e-9) a.x else a.x + ((b.x - a.x) * (y - a.y)) / (b.y - a.y)

/** Puts hidden vertices on the straight edge they lie on (or keeps them, inside merged cells); they are never "snapped". */
fun normalizeMesh(m: Mesh): Mesh {
    val v = m.vertices.map { row -> row.map { it.copy() } }
    val out = Mesh(v, m.spans)
    for (r in 0..meshRows(m)) {
        for (c in 0..meshCols(m)) {
            if (vertexVisible(m, r, c)) continue
            val p = v[r][c]
            p.snapped = false
            val e = incident(m, r, c)
            if (e.left && e.right) {
                var l = c - 1
                while (!vertexVisible(m, r, l)) l--
                var k = c + 1
                while (!vertexVisible(m, r, k)) k++
                p.y = lerpY(v[r][l], v[r][k], p.x)
            } else if (e.up && e.down) {
                var u = r - 1
                while (!vertexVisible(m, u, c)) u--
                var d = r + 1
                while (!vertexVisible(m, d, c)) d++
                p.x = lerpX(v[u][c], v[d][c], p.y)
            }
        }
    }
    return out
}

private const val ON_JUNCTION = 0.5

/** Rectangular mesh from row lines (top→bottom) and column lines; a vertex is snapped when a junction lies within 0.5 pt. */
fun gridMesh(ys: List<Double>, xs: List<Double>, spans: List<CellSpan>, junctions: List<Point>): Mesh {
    val vertices = ys.map { y -> xs.map { x -> MeshVertex(x, y, junctions.any { Math.abs(it.x - x) <= ON_JUNCTION && Math.abs(it.y - y) <= ON_JUNCTION }) } }
    return normalizeMesh(Mesh(vertices, spans))
}

/** Role of horizontal edge line `row` (0 = top) or vertical edge line `col`. */
fun edgeRole(dir: Char, line: Int, count: Int, headerRows: Int): String {
    if (dir == 'v') return if (line == 0) "outerLeft" else if (line == count) "outerRight" else "innerVertical"
    if (line == 0) return "outerTop"
    if (line == count) return "outerBottom"
    return if (line == headerRows) "headerSeparator" else "bodyRow"
}

/** Junction type of vertex r,c from the drawn edges meeting there, or null (straight run, inside a merged cell). */
fun junctionType(m: Mesh, r: Int, c: Int): String? {
    val e = incident(m, r, c)
    val n = e.n
    if (n == 4) return "cross"
    if (n == 3) return if (!e.up) "teeTop" else if (!e.down) "teeBottom" else if (!e.left) "teeLeft" else "teeRight"
    if (n != 2 || (e.up && e.down) || (e.left && e.right)) return null
    return if (e.down) (if (e.right) "cornerTL" else "cornerTR") else if (e.right) "cornerBL" else "cornerBR"
}

class MeshEdge(val dir: Char, val row: Int, val col: Int, val a: MeshVertex, val b: MeshVertex, val status: String? = null)

/** Drawn edges of the mesh, between neighbouring vertices; edges inside merged cells are left out. */
fun meshEdges(m: Mesh): List<MeshEdge> {
    val out = ArrayList<MeshEdge>()
    val v = m.vertices
    for (r in 0..meshRows(m)) for (c in 0 until meshCols(m)) if (!hInterior(m, r, c)) out.add(MeshEdge('h', r, c, v[r][c], v[r][c + 1]))
    for (r in 0 until meshRows(m)) for (c in 0..meshCols(m)) if (!vInterior(m, r, c)) out.add(MeshEdge('v', r, c, v[r][c], v[r + 1][c]))
    return out
}

/** Nearest junction within `radius`, else the point itself (not snapped). */
fun snapPoint(p: Point, junctions: List<Point>, radius: Double): MeshVertex {
    var best: Point? = null
    var bd = radius
    for (j in junctions) {
        val d = com.pagepatch.core.jsHypot(j.x - p.x, j.y - p.y)
        if (d <= bd) {
            bd = d
            best = j
        }
    }
    return best?.let { MeshVertex(it.x, it.y, true) } ?: MeshVertex(p.x, p.y, false)
}

/** Grid mesh from row lines (top→bottom) and column lines (left→right), every vertex snapped to a junction when one is within `radius`. */
fun meshFromGrid(ys: List<Double>, xs: List<Double>, junctions: List<Point>, radius: Double) =
    Mesh(ys.map { y -> xs.map { x -> snapPoint(Point(x, y), junctions, radius) } }, emptyList())

private fun mergedLength(iv: List<DoubleArray>): Double {
    val s = iv.filter { it[1] > it[0] }.sortedWith { p, q -> jsCmp(p[0] - q[0]) }
    var total = 0.0
    var cur: DoubleArray? = null
    for (x in s) {
        if (cur != null && x[0] <= cur[1]) cur[1] = Math.max(cur[1], x[1])
        else {
            if (cur != null) total += cur[1] - cur[0]
            cur = doubleArrayOf(x[0], x[1])
        }
    }
    return total + (cur?.let { it[1] - it[0] } ?: 0.0)
}

/**
 * Checks one edge against the drawn rulings: ok, off or none. `ok`: rulings lying fully inside the band
 * (edge line ± borderWidth/2) cover ≥ 80% of it. `none`: hardly anything is drawn near it (borderless edge).
 * `off`: a border is drawn there but not inside the band (vertices or border width need fixing).
 */
fun edgeStatus(a: MeshVertex, b: MeshVertex, rulings: List<Ruling>, borderWidth: Double): String {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val len = com.pagepatch.core.jsHypot(dx, dy)
    if (len < 1e-6) return "none"
    val ux = dx / len
    val uy = dy / len
    val dir = if (Math.abs(ux) >= Math.abs(uy)) 'h' else 'v'
    val half = borderWidth / 2
    val tol = 0.05
    val inBand = ArrayList<DoubleArray>()
    val near = ArrayList<DoubleArray>()
    for (r in rulings) {
        if (r.dir != dir) continue
        val p = if (dir == 'h') Point(r.a, r.pos) else Point(r.pos, r.a)
        val q = if (dir == 'h') Point(r.b, r.pos) else Point(r.pos, r.b)
        val tp = (p.x - a.x) * ux + (p.y - a.y) * uy
        val tq = (q.x - a.x) * ux + (q.y - a.y) * uy
        val t0 = Math.max(0.0, Math.min(tp, tq))
        val t1 = Math.min(len, Math.max(tp, tq))
        if (t1 <= t0) continue
        // Distance of the ruling's centre line from the edge line, at both ends of the overlap.
        fun dist(t: Double): Double {
            val f = (t - tp) / jsOr(tq - tp) { 1.0 }
            val x = p.x + (q.x - p.x) * f
            val y = p.y + (q.y - p.y) * f
            return Math.abs((x - a.x) * uy - (y - a.y) * ux)
        }
        val d = Math.max(dist(t0), dist(t1))
        if (d + r.width / 2 <= half + tol) inBand.add(doubleArrayOf(t0, t1))
        else if (d <= half + Math.max(4.0, 2 * borderWidth)) near.add(doubleArrayOf(t0, t1))
    }
    val ok = mergedLength(inBand)
    if (ok >= 0.8 * len) return "ok"
    return if (ok + mergedLength(near) < 0.2 * len) "none" else "off"
}

fun bandCheck(m: Mesh, rulings: List<Ruling>, borderWidth: Double): List<MeshEdge> =
    meshEdges(m).map { MeshEdge(it.dir, it.row, it.col, it.a, it.b, edgeStatus(it.a, it.b, rulings, borderWidth)) }

private fun coverRange(m: Mesh, r0In: Int, c0In: Int, r1In: Int, c1In: Int): IntArray {
    var r0 = r0In
    var c0 = c0In
    var r1 = r1In
    var c1 = c1In
    var grown = true
    while (grown) {
        grown = false
        for (s in m.spans) {
            val hit = s.row <= r1 && s.row + s.rowSpan - 1 >= r0 && s.col <= c1 && s.col + s.colSpan - 1 >= c0
            if (!hit) continue
            val nr0 = Math.min(r0, s.row)
            val nc0 = Math.min(c0, s.col)
            val nr1 = Math.max(r1, s.row + s.rowSpan - 1)
            val nc1 = Math.max(c1, s.col + s.colSpan - 1)
            if (nr0 != r0 || nc0 != c0 || nr1 != r1 || nc1 != c1) {
                r0 = nr0; c0 = nc0; r1 = nr1; c1 = nc1
                grown = true
            }
        }
    }
    return intArrayOf(r0, c0, r1, c1)
}

/** Merges the cells of the range (inclusive) into one cell. */
fun mergeCells(m: Mesh, ra: Int, ca: Int, rb: Int, cb: Int): Mesh {
    val (r0, c0, r1, c1) = coverRange(m, Math.min(ra, rb), Math.min(ca, cb), Math.max(ra, rb), Math.max(ca, cb))
    val spans = m.spans.filter { s -> !(s.row in r0..r1 && s.col in c0..c1) }.toMutableList()
    if (r1 > r0 || c1 > c0) spans.add(CellSpan(r0, c0, r1 - r0 + 1, c1 - c0 + 1))
    return normalizeMesh(Mesh(m.vertices, spans))
}

/** Visible vertices not on a junction, as [row, col]. */
fun unsnappedVertices(m: Mesh): List<Pair<Int, Int>> {
    val out = ArrayList<Pair<Int, Int>>()
    m.vertices.forEachIndexed { r, row -> row.forEachIndexed { c, p -> if (!p.snapped && vertexVisible(m, r, c)) out.add(r to c) } }
    return out
}

/**
 * Shares of the font size that a scanned line of text covers, measured on a 4 px/pt render: from the top of its
 * ink to the bottom of its descenders, and from the top to its baseline.
 */
const val INK_LINE_EM = 0.93
const val INK_ASCENT_EM = 0.705

/** Font size of a scanned text line: both estimates only ever underestimate, so the larger one wins. */
fun inkFontSize(b: InkBox) = Math.max(b.ascent / INK_ASCENT_EM, b.line / INK_LINE_EM)

/** Problem with the setup's shape, or null when it is consistent. */
fun setupError(vertices: List<List<MeshVertex>>, spans: List<CellSpan>, headerRows: Int): String? {
    val cols = vertices[0].size
    if (vertices.any { it.size != cols }) return "vertex rows have different lengths"
    val rows = vertices.size - 1
    if (headerRows > rows) return "headerRows $headerRows exceeds $rows rows"
    val taken = HashSet<Long>()
    for (sp in spans) {
        if (sp.row + sp.rowSpan > rows || sp.col + sp.colSpan > cols - 1) return "span at ${sp.row},${sp.col} leaves the table"
        for (r in sp.row until sp.row + sp.rowSpan) for (c in sp.col until sp.col + sp.colSpan) {
            if (!taken.add(r.toLong() * 1_000_000 + c)) return "spans overlap at $r,$c"
        }
    }
    return null
}

/** `n` evenly spaced lines from a to b (inclusive). */
fun evenLines(a: Double, b: Double, n: Int) = List(n + 1) { i -> a + ((b - a) * i) / n }

private fun cross(o: Point, a: MeshVertex, b: Point) = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

private fun inQuad(q: List<MeshVertex>, p: Point): Boolean {
    var pos = false
    var neg = false
    for (i in 0 until 4) {
        val c = cross(Point(q[i].x, q[i].y), q[(i + 1) % 4], p)
        if (c > 1e-9) pos = true
        if (c < -1e-9) neg = true
    }
    return !(pos && neg)
}

/** Merged cell (as its span) that contains the point, or null outside the table. */
fun cellAt(m: Mesh, p: Point): CellSpan? {
    val v = m.vertices
    for (r in 0 until meshRows(m)) for (c in 0 until meshCols(m)) {
        if (inQuad(listOf(v[r][c], v[r][c + 1], v[r + 1][c + 1], v[r + 1][c]), p)) return cellAnchor(m.spans, r, c)
    }
    return null
}

private fun distToSegment(p: Point, a: MeshVertex, b: MeshVertex): Double {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val l2 = dx * dx + dy * dy
    val t = if (l2 != 0.0) Math.max(0.0, Math.min(1.0, ((p.x - a.x) * dx + (p.y - a.y) * dy) / l2)) else 0.0
    return com.pagepatch.core.jsHypot(p.x - a.x - t * dx, p.y - a.y - t * dy)
}

/** Cell a content box belongs to (by its centre), and whether it crosses a band or leaves that cell. */
fun placeContent(m: Mesh, r: Rect, borderWidth: Double): Pair<CellSpan?, Boolean> {
    val cell = cellAt(m, Point((r.x0 + r.x1) / 2, (r.y0 + r.y1) / 2)) ?: return null to true
    val corners = listOf(Point(r.x0, r.y0), Point(r.x1, r.y0), Point(r.x1, r.y1), Point(r.x0, r.y1))
    if (corners.any { cellAt(m, it) != cell }) return cell to true
    val half = borderWidth / 2
    return cell to meshEdges(m).any { e -> corners.any { distToSegment(it, e.a, e.b) < half } }
}

/** Splits every merged cell touching the range; vertices shown again snap to junctions near them. */
fun splitCells(m: Mesh, ra: Int, ca: Int, rb: Int, cb: Int, junctions: List<Point>, radius: Double): Mesh {
    val (r0, c0, r1, c1) = coverRange(m, Math.min(ra, rb), Math.min(ca, cb), Math.max(ra, rb), Math.max(ca, cb))
    val out = Mesh(m.vertices, m.spans.filter { s -> !(s.row in r0..r1 && s.col in c0..c1) })
    val vertices = m.vertices.mapIndexed { r, row -> row.mapIndexed { c, p -> if (!vertexVisible(m, r, c) && vertexVisible(out, r, c)) snapPoint(Point(p.x, p.y), junctions, radius) else p } }
    return normalizeMesh(Mesh(vertices, out.spans))
}

/**
 * Splits row `row` in two (`delta` 1) or removes the line under it, joining it with the next row (`delta` -1, the
 * last row joins the one above). Other vertices stay where they are; spans adjust.
 */
fun changeRows(m: Mesh, row: Int, delta: Int, junctions: List<Point>, radius: Double): Mesh {
    val v = m.vertices
    if (delta == 1) {
        val mid = v[row].mapIndexed { c, p -> snapPoint(Point((p.x + v[row + 1][c].x) / 2, (p.y + v[row + 1][c].y) / 2), junctions, radius) }
        val vertices = v.subList(0, row + 1) + listOf(mid) + v.subList(row + 1, v.size)
        val spans = m.spans.map { s -> if (s.row > row) s.copy(row = s.row + 1) else if (s.row + s.rowSpan - 1 >= row) s.copy(rowSpan = s.rowSpan + 1) else s }
        return normalizeMesh(Mesh(vertices, spans))
    }
    if (meshRows(m) < 2) return m
    val line = Math.min(row + 1, meshRows(m) - 1)
    val vertices = v.filterIndexed { i, _ -> i != line }
    val spans = m.spans
        .map { s -> if (s.row >= line) s.copy(row = s.row - 1) else if (s.row + s.rowSpan > line) s.copy(rowSpan = s.rowSpan - 1) else s }
        .filter { it.rowSpan > 1 || it.colSpan > 1 }
    return normalizeMesh(Mesh(vertices, dedupe(spans)))
}

private fun transpose(m: Mesh) = Mesh(m.vertices[0].indices.map { c -> m.vertices.map { it[c] } }, m.spans.map { CellSpan(it.col, it.row, it.colSpan, it.rowSpan) })

/** Column counterpart of `changeRows`. */
fun changeCols(m: Mesh, col: Int, delta: Int, junctions: List<Point>, radius: Double): Mesh =
    normalizeMesh(transpose(changeRows(transpose(m), col, delta, junctions, radius)))

/** Removing a line can make two spans start at the same cell; the larger one wins. */
private fun dedupe(spans: List<CellSpan>): List<CellSpan> {
    val out = ArrayList<CellSpan>()
    for (s in spans.sortedWith { a, b -> b.rowSpan * b.colSpan - a.rowSpan * a.colSpan }) {
        if (out.none { o -> s.row < o.row + o.rowSpan && o.row < s.row + s.rowSpan && s.col < o.col + o.colSpan && o.col < s.col + s.colSpan }) out.add(s)
    }
    return out
}

/** Row and column lines of a mesh: per line, the mean of its snapped visible vertices (all vertices when none is snapped). */
fun meshLines(m: Mesh): Pair<MutableList<Double>, MutableList<Double>> {
    fun pick(pts: List<Pair<MeshVertex, Boolean>>, y: Boolean): Double {
        val good = pts.filter { it.second && it.first.snapped }
        val use = good.ifEmpty { pts }
        return use.fold(0.0) { s, q -> s + if (y) q.first.y else q.first.x } / use.size
    }
    val ys = m.vertices.mapIndexed { r, row -> pick(row.mapIndexed { c, p -> p to vertexVisible(m, r, c) }, true) }.toMutableList()
    val xs = m.vertices[0].indices.map { c -> pick(m.vertices.mapIndexed { r, row -> row[c] to vertexVisible(m, r, c) }, false) }.toMutableList()
    return ys to xs
}

/** Every cell a rectangle: vertices aligned to their row and column lines. */
fun rectifyMesh(m: Mesh, junctions: List<Point>): Mesh {
    val (ys, xs) = meshLines(m)
    return gridMesh(ys, xs, m.spans, junctions)
}

/** Moves vertex r,c to p by moving its whole row line and column line, so all cells stay rectangles. */
fun moveGridVertex(m: Mesh, r: Int, c: Int, p: Point, junctions: List<Point>): Mesh {
    val (ys, xs) = meshLines(m)
    ys[r] = p.y
    xs[c] = p.x
    return gridMesh(ys, xs, m.spans, junctions)
}

/** Spans after inserting a row at `at` (the new row's index): spans across it grow, spans below move down. */
fun spansInsertRow(spans: List<CellSpan>, at: Int): List<CellSpan> =
    spans.map { s -> if (s.row >= at) s.copy(row = s.row + 1) else if (s.row + s.rowSpan > at) s.copy(rowSpan = s.rowSpan + 1) else s }

/** Spans after deleting row `index`: spans across it shrink (1×1 ones are dropped), spans below move up. */
fun spansDeleteRow(spans: List<CellSpan>, index: Int): List<CellSpan> = spans
    .map { s -> if (s.row > index) s.copy(row = s.row - 1) else if (s.row + s.rowSpan > index) s.copy(rowSpan = s.rowSpan - 1) else s }
    .filter { it.rowSpan > 0 && (it.rowSpan > 1 || it.colSpan > 1) }

private fun flip(spans: List<CellSpan>) = spans.map { CellSpan(it.col, it.row, it.colSpan, it.rowSpan) }
fun spansInsertCol(spans: List<CellSpan>, at: Int) = flip(spansInsertRow(flip(spans), at))
fun spansDeleteCol(spans: List<CellSpan>, index: Int) = flip(spansDeleteRow(flip(spans), index))
