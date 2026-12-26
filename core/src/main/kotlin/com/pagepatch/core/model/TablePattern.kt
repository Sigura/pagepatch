package com.pagepatch.core.model

import com.pagepatch.core.Color
import com.pagepatch.core.json.Json

/** Port of model/tablePattern.ts. */
interface PatternLine {
    /** 'h' or 'v' */
    val dir: Char
    val pos: Double
    val a: Double
    val b: Double
    val width: Double
    val color: Color
}

private fun r2(n: Double) = jsRound(n * 100) / 100

private fun styleKey(s: List<BorderStroke>): String = Json.Arr(
    s.map { x -> Json.Arr(listOf(num(r2(x.offset)), num(r2(x.width)), Json.Str(x.color.space), Json.Arr(x.color.values.map { num(r2(it)) }))) },
).stringify()

/**
 * Strokes along one mesh edge: parallel lines within the band (or 1.5 pt when the band is thinner)
 * covering ≥ 80% of the edge between the junction areas at its ends.
 */
private fun edgeStrokes(lines: List<PatternLine>, dir: Char, pos: Double, a: Double, b: Double, borderWidth: Double): List<BorderStroke> {
    val reach = Math.max(borderWidth, 1.5)
    val inner0 = a + reach
    val inner1 = b - reach
    val len = Math.max(inner1 - inner0, (b - a) * 0.5)
    val lo = if (inner1 > inner0) inner0 else a + (b - a) * 0.25
    val hi = if (inner1 > inner0) inner1 else b - (b - a) * 0.25
    val out = LinkedHashMap<String, BorderStroke>()
    for (l in lines) {
        if (l.dir != dir || Math.abs(l.pos - pos) > reach) continue
        val cover = Math.min(hi, l.b) - Math.max(lo, l.a)
        if (cover < 0.8 * len) continue
        val s = BorderStroke(r2(l.pos - pos), r2(l.width), l.color)
        out[styleKey(listOf(s))] = s
    }
    return out.values.sortedWith { p, q -> jsCmp(p.offset - q.offset) }
}

/** Most frequent value; the first one seen wins ties. */
private fun <T> mode(items: List<T>, key: (T) -> String): T? {
    val counts = LinkedHashMap<String, Pair<T, IntArray>>()
    for (t in items) {
        val k = key(t)
        val c = counts[k]
        if (c != null) c.second[0]++ else counts[k] = t to intArrayOf(1)
    }
    var best: Pair<T, IntArray>? = null
    for (c in counts.values) if (best == null || c.second[0] > best.second[0]) best = c
    return best?.first
}

/** Stroke set for an edge role; a missing header separator draws like a body row. */
fun roleStrokes(p: TablePattern, role: String): List<BorderStroke> = p.edges[role] ?: (if (role == "headerSeparator") p.edges["bodyRow"] else null) ?: emptyList()

/** Header rows of a table: from its setup, else the first row (Step 1 default). */
fun headerRowsOf(t: Table): Int = t.setup?.headerRows ?: Math.min(1, t.rows.size - 1)

/** Body rows that repeat: rows under the header with no merged cell in them. */
fun zebraRows(rows: Int, headerRows: Int, spans: List<CellSpan>): List<Int> =
    (0 until rows).filter { r -> r >= headerRows && !spans.any { r >= it.row && r < it.row + it.rowSpan } }

/** Shortest period p with fill(row i) = fill(row i+p), seen repeating at least once; null when the fills don't repeat. */
private fun zebra(fills: List<List<Color?>>): List<List<Color?>>? {
    fun key(row: List<Color?>) = Json.Arr(row.map { it.toJsonOrNull() }).stringify()
    for (p in 1 until fills.size) {
        if (fills.indices.all { i -> i + p >= fills.size || key(fills[i]) == key(fills[i + p]) }) return fills.subList(0, p)
    }
    return null
}

/**
 * Cuts the border look of a vector table at its mesh. `ys`/`xs` are the row and column lines; the mesh
 * tells whether vertex r,c sat on a junction. Pieces cut at an off-junction vertex are used only when a
 * role has no clean piece.
 */
fun extractPattern(lines: List<PatternLine>, table: Table, mesh: Mesh, ys: List<Double>, xs: List<Double>, borderWidth: Double, headerRows: Int): TablePattern {
    val rows = ys.size - 1
    val cols = xs.size - 1
    fun snapped(r: Int, c: Int) = mesh.vertices.getOrNull(r)?.getOrNull(c)?.snapped ?: false
    class Piece(val strokes: List<BorderStroke>, val clean: Boolean) {
        val key by lazy { styleKey(strokes) }
    }
    val pieces = LinkedHashMap<String, MutableList<Piece>>()
    fun add(role: String, strokes: List<BorderStroke>, clean: Boolean) { pieces.getOrPut(role) { ArrayList() }.add(Piece(strokes, clean)) }
    fun covered(dir: Char, r: Int, c: Int) = mesh.spans.any { s ->
        if (dir == 'h') r > s.row && r < s.row + s.rowSpan && c >= s.col && c < s.col + s.colSpan
        else c > s.col && c < s.col + s.colSpan && r >= s.row && r < s.row + s.rowSpan
    }
    for (r in 0..rows) {
        for (c in 0 until cols) {
            if (covered('h', r, c)) continue
            add(edgeRole('h', r, rows, headerRows), edgeStrokes(lines, 'h', ys[r], xs[c], xs[c + 1], borderWidth), snapped(r, c) && snapped(r, c + 1))
        }
    }
    for (c in 0..cols) {
        for (r in 0 until rows) {
            if (covered('v', r, c)) continue
            add(edgeRole('v', c, cols, headerRows), edgeStrokes(lines, 'v', xs[c], ys[r + 1], ys[r], borderWidth), snapped(r, c) && snapped(r + 1, c))
        }
    }
    val edges = LinkedHashMap<String, List<BorderStroke>>()
    for ((role, list) in pieces) {
        val clean = list.filter { it.clean }
        edges[role] = mode(clean.ifEmpty { list }) { it.key }!!.strokes
    }
    val junctions = LinkedHashMap<String, Boolean>()
    for (r in 0..rows) {
        for (c in 0..cols) {
            val t = junctionType(mesh, r, c) ?: continue
            junctions[t] = (junctions[t] ?: true) && !snapped(r, c)
        }
    }
    fun fillOf(r: Int, c: Int) = table.cells.firstOrNull { it.row == r && it.col == c }?.fill
    val body = zebraRows(rows, headerRows, mesh.spans).map { r -> List(cols) { c -> fillOf(r, c) } }
    return TablePattern(edges, junctions, zebra(body))
}
