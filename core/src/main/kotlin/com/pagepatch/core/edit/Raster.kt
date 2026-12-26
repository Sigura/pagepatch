package com.pagepatch.core.edit

import com.pagepatch.core.Color
import com.pagepatch.core.Matrix
import com.pagepatch.core.Rect
import com.pagepatch.core.model.CellSpan
import com.pagepatch.core.model.Mesh
import com.pagepatch.core.model.MeshVertex
import com.pagepatch.core.model.RasterLook
import com.pagepatch.core.model.cellAnchor
import com.pagepatch.core.model.edgeRole
import com.pagepatch.core.model.junctionType
import com.pagepatch.core.model.meshEdges

/** Port of edit/raster.ts: the redraw of a scanned table from pieces of its scan. */

/** A scanned table's grid: row lines top→bottom, column lines left→right, merges, header rows. */
class RasterGrid(val ys: List<Double>, val xs: List<Double>, val spans: List<CellSpan>, val headerRows: Int, val snapped: List<List<Boolean>>? = null)

/** Anchor cell of the new grid: the original cell it shows (`src`), or none; `blank`: its scan is replaced; `fill`: a fill set for it (None = paper). */
class RasterCell(val r: Int, val c: Int, val src: CellRef?, val blank: Boolean, val fill: EditOp.Background = EditOp.Background.Unset)

class ImagePiece(val key: String, val ctm: Matrix)

/** The scan: its CTM at the Do and its resource name in the page resources. `crop`: a piece holding the area `src`; null = the whole scan under the clip. */
class RasterImage(val ctm: Matrix, val key: String, val bbox: Rect, val crop: ((Rect) -> ImagePiece?)? = null)

class RasterInput(
    val image: RasterImage,
    val orig: RasterGrid,
    /** null: the table was deleted. */
    val next: RasterGrid?,
    val cells: List<RasterCell>,
    val borderWidth: Double,
    val look: RasterLook,
    /** Shift of the scan under the table (the change of its bottom edge). */
    val belowShift: Double,
)

private fun rnum(n: Double) = precision12(n)

fun fillOp(c: Color): String {
    val v = c.values.joinToString(" ") { rnum(it) }
    return when (c.space) { "rgb" -> "$v rg"; "cmyk" -> "$v k"; "gray" -> "$v g"; else -> "1 g" }
}

private fun rectOp(r: Rect) = "${rnum(r.x0)} ${rnum(r.y0)} ${rnum(r.x1 - r.x0)} ${rnum(r.y1 - r.y0)} re"
private fun meshOf(g: RasterGrid) = Mesh(g.ys.mapIndexed { r, y -> g.xs.mapIndexed { c, x -> MeshVertex(x, y, g.snapped?.getOrNull(r)?.getOrNull(c) ?: true) } }, g.spans)
private fun intersect(a: Rect, b: Rect): Rect? {
    val r = Rect(Math.max(a.x0, b.x0), Math.max(a.y0, b.y0), Math.min(a.x1, b.x1), Math.min(a.y1, b.y1))
    return if (r.x1 - r.x0 > 1e-6 && r.y1 - r.y0 > 1e-6) r else null
}
private fun inset(r: Rect, d: Double) = Rect(r.x0 + d, r.y0 + d, r.x1 - d, r.y1 - d)
private fun cellRect(g: RasterGrid, s: CellSpan) = Rect(g.xs[s.col], g.ys[s.row + s.rowSpan], g.xs[s.col + s.colSpan], g.ys[s.row])

/**
 * Fill drawn under an anchor cell of the new grid (null = paper): its own fill, else its original cell's measured
 * fill; inserted cells take the fill of the nearest kept cell of their column on the same side of the header.
 */
fun rasterCellFill(look: RasterLook, cells: List<RasterCell>, next: RasterGrid, cell: RasterCell): Color? {
    when (val f = cell.fill) {
        is EditOp.Background.Fill -> return f.color
        EditOp.Background.None -> return null
        EditOp.Background.Unset -> {}
    }
    fun header(r: Int) = r < next.headerRows
    val peer = if (cell.src != null) null
    else cells.filter { it.src != null && it.c == cell.c && header(it.r) == header(cell.r) }.sortedBy { Math.abs(it.r - cell.r) }.firstOrNull()
    val s = cell.src ?: peer?.src ?: return null
    return look.fills?.getOrNull(s.row)?.getOrNull(s.col)
}

private class Piece(val line: Double, val a: Double, val b: Double)

/**
 * Redraw of a scanned table after a structural edit, appended at the end of the page: the scan is never resampled.
 * Paper over the old and new area; the scan under the table, shifted; every kept cell as a crop of its original
 * interior at the original size (top-left aligned, clipped to the new cell); borders tiled along their length from a
 * clean piece of an original edge of the same role; junction squares cut from an original junction of the same type
 * (snapped vertices first).
 */
fun rasterTableContent(o: RasterInput): String {
    val image = o.image
    val orig = o.orig
    val next = o.next
    val look = o.look
    // Half the band: the border plus a margin for the blur of a scanned line.
    val e = o.borderWidth / 2 + Math.max(1.0, o.borderWidth / 2)
    /** The scan's area `src` (default: under the clip) shifted by dx, dy and clipped. */
    fun draw(clip: Rect, dx: Double, dy: Double, src: Rect = Rect(clip.x0 - dx, clip.y0 - dy, clip.x1 - dx, clip.y1 - dy)): String {
        val piece = image.crop?.invoke(src)
        val ctm = piece?.ctm ?: image.ctm
        val key = piece?.key ?: image.key
        return "q ${rectOp(clip)} W n 1 0 0 1 ${rnum(dx)} ${rnum(dy)} cm ${ctm.joinToString(" ") { rnum(it) }} cm /$key Do Q"
    }
    val out = arrayListOf("q")
    val origBox = inset(cellRect(orig, CellSpan(0, 0, orig.ys.size - 1, orig.xs.size - 1)), -e)
    val covers = arrayListOf(origBox)
    // The whole width under the table moves, like the vector content there; past the page bottom it is kept for the page flow.
    val strip = intersect(Rect(image.bbox.x0, image.bbox.y0, image.bbox.x1, origBox.y0), image.bbox)
    val shift = if (next != null) o.belowShift else 0.0
    if (strip != null && Math.abs(shift) > 1e-6) covers.add(strip)
    if (next != null) covers.add(inset(cellRect(next, CellSpan(0, 0, next.ys.size - 1, next.xs.size - 1)), -e))
    out.add("${fillOp(look.paper)} ${covers.joinToString(" ") { rectOp(it) }} f")
    if (strip != null && Math.abs(shift) > 1e-6) {
        out.add(draw(Rect(strip.x0, strip.y0 + shift, strip.x1, Math.min(strip.y1 + shift, origBox.y0 + shift)), 0.0, shift))
    }
    if (next == null) return (out + "Q").joinToString("\n")

    val om = meshOf(orig)
    val nm = meshOf(next)
    for (cell in o.cells) {
        val span = cellAnchor(nm.spans, cell.r, cell.c)
        val nb = cellRect(next, span)
        val fill = rasterCellFill(look, o.cells, next, cell)
        if (fill != null) out.add("${fillOp(fill)} ${rectOp(nb)} f")
        val src = cell.src
        if (src == null || cell.blank) continue
        val ob = cellRect(orig, cellAnchor(om.spans, src.row, src.col))
        val dx = nb.x0 - ob.x0
        val dy = nb.y1 - ob.y1
        val inner = inset(ob, e)
        val clip = intersect(Rect(inner.x0 + dx, inner.y0 + dy, inner.x1 + dx, inner.y1 + dy), inset(nb, e))
        if (clip != null) out.add(draw(clip, dx, dy))
    }

    fun role(g: RasterGrid, dir: Char, line: Int) = edgeRole(dir, line, if (dir == 'h') g.ys.size - 1 else g.xs.size - 1, g.headerRows)
    // Longest clean piece (clear of both junctions) of an original edge per role, and per role and side of the header
    // for vertical edges (header cells may have their own fill beside the line).
    val pieces = LinkedHashMap<String, Piece>()
    fun pieceKeys(dir: Char, r: String, inHeader: Boolean) = if (dir == 'v') listOf("v|$r|$inHeader", "v|$r") else listOf("h|$r")
    for (ed in meshEdges(om)) {
        val line = if (ed.dir == 'h') orig.ys[ed.row] else orig.xs[ed.col]
        val a = if (ed.dir == 'h') ed.a.x else ed.b.y
        val b = if (ed.dir == 'h') ed.b.x else ed.a.y
        val piece = Piece(line, Math.min(a, b) + e + 1, Math.max(a, b) - e - 1)
        if (piece.b - piece.a < 1) continue
        for (k in pieceKeys(ed.dir, role(orig, ed.dir, if (ed.dir == 'h') ed.row else ed.col), ed.row < orig.headerRows)) {
            val cur = pieces[k]
            if (cur == null || piece.b - piece.a > cur.b - cur.a) pieces[k] = piece
        }
    }
    fun pieceFor(dir: Char, r: String, inHeader: Boolean = false): Piece? =
        pieceKeys(dir, r, inHeader).firstNotNullOfOrNull { pieces[it] }
            ?: pieces["$dir|${if (dir == 'h') "bodyRow" else "innerVertical"}"]
            ?: pieces.entries.firstOrNull { it.key.startsWith(dir) }?.value
    // Neighbouring pieces overlap by OV, the later one on top: two clips that only abut would each be antialiased at the
    // join and leave a light seam wherever it falls between device pixels.
    val ov = 0.5
    /** Tiles piece `p` along [from, to] of the line at `at` (the piece repeats, never stretches). */
    fun tile(dir: Char, p: Piece, at: Double, from: Double, to: Double) {
        val len = p.b - p.a - ov
        var s = from
        while (s < to - 1e-6) {
            val t = Math.min(s + len + ov, to)
            // The whole piece is the source, so every tile of a line shares one crop.
            if (dir == 'h') out.add(draw(Rect(s, at - e, t, at + e), s - p.a, at - p.line, Rect(p.a, p.line - e, p.b, p.line + e)))
            else out.add(draw(Rect(at - e, s, at + e, t), at - p.line, s - p.a, Rect(p.line - e, p.a, p.line + e, p.b)))
            s += len
        }
    }

    // Source junction per type and per type + roles of the lines meeting there (a cross on the header separator has the
    // header fill in its upper half, one between body rows does not).
    val junctions = LinkedHashMap<String, DoubleArray>()
    fun jKeys(g: RasterGrid, m: Mesh, r: Int, c: Int): List<String> {
        val t = junctionType(m, r, c) ?: return emptyList()
        return listOf("$t|${role(g, 'h', r)}|${role(g, 'v', c)}", t)
    }
    for (pass in 0 until 2) {
        om.vertices.forEachIndexed { r, row ->
            row.forEachIndexed { c, v ->
                for (k in jKeys(orig, om, r, c)) if (!junctions.containsKey(k) && (pass == 1 || v.snapped)) junctions[k] = doubleArrayOf(orig.xs[c], orig.ys[r])
            }
        }
    }
    fun junctionAt(r: Int, c: Int) = jKeys(next, nm, r, c).firstNotNullOfOrNull { junctions[it] }
    // Runs break at every junction square and stop inside it, so the band of a crossing line (which carries the paper
    // beside that line) never paints over this one.
    fun endTrim(r: Int, c: Int) = if (junctionAt(r, c) != null) e - ov else 0.0
    val drawn = meshEdges(nm).map { "${it.dir}${it.row},${it.col}" }.toHashSet()
    val rows = next.ys.size - 1
    val cols = next.xs.size - 1
    for (r in 0..rows) {
        var c = 0
        while (c < cols) {
            if ("h$r,$c" !in drawn) {
                c++
                continue
            }
            var end = c + 1
            while (end < cols && "h$r,$end" in drawn && junctionAt(r, end) == null) end++
            val p = pieceFor('h', role(next, 'h', r))
            if (p != null) tile('h', p, next.ys[r], next.xs[c] + endTrim(r, c), next.xs[end] - endTrim(r, end))
            c = end
        }
    }
    for (c in 0..cols) {
        var r = 0
        while (r < rows) {
            if ("v$r,$c" !in drawn) {
                r++
                continue
            }
            var end = r + 1
            while (end < rows && "v$end,$c" in drawn && junctionAt(end, c) == null) end++
            val p = pieceFor('v', role(next, 'v', c), r < next.headerRows)
            if (p != null) tile('v', p, next.xs[c], next.ys[end] + endTrim(end, c), next.ys[r] - endTrim(r, c))
            r = end
        }
    }
    nm.vertices.forEachIndexed { r, row ->
        row.indices.forEach { c ->
            val src = junctionAt(r, c) ?: return@forEach
            val x = next.xs[c]
            val y = next.ys[r]
            out.add(draw(Rect(x - e, y - e, x + e, y + e), x - src[0], y - src[1]))
        }
    }
    out.add("Q")
    return out.joinToString("\n")
}
