package com.pagepatch.core.edit

import com.pagepatch.core.Color
import com.pagepatch.core.Rect
import com.pagepatch.core.apply
import com.pagepatch.core.invert
import com.pagepatch.core.json.Json
import com.pagepatch.core.model.Cell
import com.pagepatch.core.model.CellSpan
import com.pagepatch.core.model.Mesh
import com.pagepatch.core.model.PageModel
import com.pagepatch.core.model.Point
import com.pagepatch.core.model.Ruling
import com.pagepatch.core.model.Table
import com.pagepatch.core.model.TableSetup
import com.pagepatch.core.model.cellAnchor
import com.pagepatch.core.model.evenLines
import com.pagepatch.core.model.inkFontSize
import com.pagepatch.core.model.jsRound
import com.pagepatch.core.model.meshFromGrid
import com.pagepatch.core.model.meshLines
import com.pagepatch.core.model.rectifyMesh
import com.pagepatch.core.model.toJson
import com.pagepatch.core.model.toJsonOrNull
import com.pagepatch.core.pixels.DetectedLines
import com.pagepatch.core.pixels.Look
import com.pagepatch.core.pixels.Region
import com.pagepatch.core.pixels.detectLines
import com.pagepatch.core.viewer.pageToPixels

/**
 * The Table tool's logic, from the web editor's TableSetup.tsx and TableOverlay.tsx: the setup draft for a drawn
 * rectangle or a clicked table, the mesh it starts from, the defineTable op, and the cell helpers of the overlay.
 */

/** Row lines top→bottom and column lines left→right of a table. */
fun gridOf(t: Table): Pair<List<Double>, List<Double>> =
    (listOf(t.rows[0].y1) + t.rows.map { it.y0 }) to (listOf(t.cols[0].x0) + t.cols.map { it.x1 })

/** Proposes row and column boundaries for a drawn rectangle from the text runs inside it. */
fun proposeGrid(model: PageModel, r: Rect): Pair<List<Double>, List<Double>> {
    val runs = model.textBoxes.flatMap { it.runs }.filter { x ->
        val cx = (x.bbox.x0 + x.bbox.x1) / 2
        val cy = (x.bbox.y0 + x.bbox.y1) / 2
        cx > r.x0 && cx < r.x1 && cy > r.y0 && cy < r.y1
    }
    fun merge(iv: List<DoubleArray>, gap: Double): List<DoubleArray> {
        val out = ArrayList<DoubleArray>()
        for (v in iv.sortedWith { p, q -> jsCmp(p[0] - q[0]) }) {
            val last = out.lastOrNull()
            if (last != null && v[0] <= last[1] + gap) last[1] = Math.max(last[1], v[1]) else out.add(doubleArrayOf(v[0], v[1]))
        }
        return out
    }
    fun between(iv: List<DoubleArray>) = iv.drop(1).mapIndexed { i, v -> (iv[i][1] + v[0]) / 2 }
    val rows = merge(runs.map { doubleArrayOf(it.bbox.y0, it.bbox.y1) }, 0.0)
    val cols = merge(runs.map { doubleArrayOf(it.bbox.x0, it.bbox.x1) }, 8.0)
    return (listOf(r.y1) + between(rows).reversed() + r.y0) to (listOf(r.x0) + between(cols) + r.x1)
}

private fun jsCmp(d: Double) = if (d < 0) -1 else if (d > 0) 1 else 0

/** A page region rendered for measuring, and the map from a page rectangle to its pixels. */
class RegionPixels(val region: Region, val toPx: (Rect) -> Rect)

/**
 * Pixel frame of a page region rendered at about `pxPerPt` (at most 16 Mpx, as the web caps its canvas): `matrix`
 * maps user space to the region's pixels, whose size is `width`×`height`; the region starts at pixel (`left`, `top`)
 * of the whole page at that scale, `pageWidth`×`pageHeight`.
 */
class RegionFrame(
    val matrix: DoubleArray, val left: Int, val top: Int, val width: Int, val height: Int, val pageWidth: Int, val pageHeight: Int,
    val toPx: (Rect) -> Rect, val toPage: (Double, Double) -> DoubleArray,
)

fun regionFrame(view: Rect, rotate: Double, rect: Rect, pxPerPt: Double): RegionFrame {
    val scale = Math.min(pxPerPt, Math.sqrt(16e6 / Math.max(1.0, (rect.x1 - rect.x0) * (rect.y1 - rect.y0))))
    val m = pageToPixels(view, rotate, scale)
    fun css(q: Rect): Rect {
        val a = apply(m, q.x0, q.y0)
        val b = apply(m, q.x1, q.y1)
        return Rect(Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[0], b[0]), Math.max(a[1], b[1]))
    }
    val c = css(rect)
    val l = Math.floor(c.x0)
    val t = Math.floor(c.y0)
    val inv = invert(m)!!
    val shifted = doubleArrayOf(m[0], m[1], m[2], m[3], m[4] - l, m[5] - t)
    val page = css(view)
    return RegionFrame(
        shifted, l.toInt(), t.toInt(), (Math.ceil(c.x1) - l).toInt(), (Math.ceil(c.y1) - t).toInt(),
        Math.round(page.x1 - page.x0).toInt(), Math.round(page.y1 - page.y0).toInt(),
        { q -> css(q).let { Rect(it.x0 - l, it.y0 - t, it.x1 - l, it.y1 - t) } },
        { x, y -> apply(inv, l + x + 0.5, t + y + 0.5) },
    )
}

/** Detected grid; `spans`: merges detection proposes where inner borders are not drawn. */
class SetupGrid(val ys: List<Double>, val xs: List<Double>, val spans: List<CellSpan> = emptyList())

/** What the Table tool starts from. `raster`: border lines found in the pixels of a scanned table. */
class SetupDraft(
    val pageIndex: Int,
    val tableId: String,
    val rect: Rect,
    val rows: Int,
    val cols: Int,
    val borderWidth: Double,
    val headerRows: Int,
    val grid: SetupGrid?,
    val setup: TableSetup? = null,
    val raster: DetectedLines? = null,
)

private fun overlap(a: Rect, b: Rect) = Math.max(0.0, Math.min(a.x1, b.x1) - Math.max(a.x0, b.x0)) * Math.max(0.0, Math.min(a.y1, b.y1) - Math.max(a.y0, b.y0))
private fun area(r: Rect) = (r.x1 - r.x0) * (r.y1 - r.y0)

private fun within(r: Ruling, rect: Rect, m: Double) =
    if (r.dir == 'h') r.pos >= rect.y0 - m && r.pos <= rect.y1 + m && r.b >= rect.x0 - m && r.a <= rect.x1 + m
    else r.pos >= rect.x0 - m && r.pos <= rect.x1 + m && r.b >= rect.y0 - m && r.a <= rect.y1 + m

/** Render scale of the regions the Table tool measures. */
const val MEASURE_PX_PER_PT = 4.0

/**
 * Border lines found in the pixels when the page has no vector rulings in `rect` (a scanned table). `render` gives the
 * page region at MEASURE_PX_PER_PT, or null when it can't be rendered.
 */
fun scanLines(model: PageModel, rect: Rect, render: (Rect) -> RegionPixels?, checkCancel: () -> Unit = {}): DetectedLines? {
    if (model.rulings.any { within(it, rect, 2.0) }) return null
    val pad = Rect(rect.x0 - 4, rect.y0 - 4, rect.x1 + 4, rect.y1 + 4)
    val region = render(pad) ?: return null
    val px = region.toPx(pad)
    val found = detectLines(region.region, Math.max(8.0, (30 * (px.x1 - px.x0)) / (pad.x1 - pad.x0)), checkCancel = checkCancel)
    val rulings = found.rulings.filter { within(it, rect, 4.0) }
    if (rulings.count { it.dir == 'h' } < 2 || rulings.count { it.dir == 'v' } < 2) return null
    return DetectedLines(rulings, found.junctions)
}

/** Step 1 defaults: from the table the rectangle mostly covers (or that was clicked), else proposed from what is inside it. */
fun setupDraft(model: PageModel, rect: Rect, clicked: Table?, newId: String, render: (Rect) -> RegionPixels?, checkCancel: () -> Unit = {}): SetupDraft {
    val table = clicked ?: model.tables.firstOrNull { overlap(it.bbox, rect) > 0.5 * area(it.bbox) }
    val raster = scanLines(model, table?.bbox ?: rect, render, checkCancel)
    if (table != null) {
        val s = table.setup
        val (ys, xs) = gridOf(table)
        val spans = table.cells.filter { it.rowSpan != null || it.colSpan != null }.map { CellSpan(it.row, it.col, it.rowSpan ?: 1, it.colSpan ?: 1) }
        return SetupDraft(
            model.pageIndex, table.id, table.bbox, table.rows.size, table.cols.size, s?.borderWidth ?: table.borderStyle?.width ?: 0.0,
            s?.headerRows ?: Math.min(1, table.rows.size), SetupGrid(ys, xs, spans), s, raster,
        )
    }
    if (raster != null) {
        fun lines(dir: Char): List<Double> {
            val out = ArrayList<Double>()
            for (p in raster.rulings.filter { it.dir == dir }.map { it.pos }.sortedWith { a, b -> jsCmp(a - b) }) if (out.isEmpty() || p - out.last() > 2) out.add(p)
            return out
        }
        val ys = lines('h').reversed()
        val xs = lines('v')
        val widths = raster.rulings.map { it.width }.sortedWith { a, b -> jsCmp(a - b) }
        val borderWidth = jsRound(widths[widths.size / 2] * 20) / 20
        val box = Rect(xs[0], ys.last(), xs.last(), ys[0])
        return SetupDraft(model.pageIndex, newId, box, ys.size - 1, xs.size - 1, borderWidth, 1, SetupGrid(ys, xs), raster = raster)
    }
    val (rows, cols) = proposeGrid(model, rect)
    // Most common ruling width inside the rectangle.
    val counts = LinkedHashMap<Double, Int>()
    for (r in model.rulings) {
        val b = if (r.dir == 'h') Rect(r.a, r.pos, r.b, r.pos) else Rect(r.pos, r.a, r.pos, r.b)
        if (b.x0 >= rect.x0 - 2 && b.x1 <= rect.x1 + 2 && b.y0 >= rect.y0 - 2 && b.y1 <= rect.y1 + 2) {
            val w = jsRound(r.width * 100) / 100
            counts[w] = (counts[w] ?: 0) + 1
        }
    }
    val borderWidth = counts.entries.sortedByDescending { it.value }.firstOrNull()?.key ?: 0.0
    return SetupDraft(model.pageIndex, newId, rect, rows.size - 1, cols.size - 1, borderWidth, 1, SetupGrid(rows, cols))
}

/** Junctions the setup snaps to: the scan's or the page's, within 12 pt of the draft. */
fun setupJunctions(d: SetupDraft, model: PageModel): List<Point> {
    val r = d.rect
    val m = 12
    return (d.raster?.junctions ?: model.junctions).filter { it.x >= r.x0 - m && it.x <= r.x1 + m && it.y >= r.y0 - m && it.y <= r.y1 + m }
}

fun setupRulings(d: SetupDraft, model: PageModel): List<Ruling> = d.raster?.rulings ?: model.rulings

/** The mesh after Step 1: the stored setup, the detected grid, or even lines, as rectangles. */
fun initialMesh(d: SetupDraft, rows: Int, cols: Int, junctions: List<Point>, radius: Double): Mesh {
    val s = d.setup
    if (s != null && s.vertices.size == rows + 1 && s.vertices[0].size == cols + 1) return rectifyMesh(Mesh(s.vertices, s.spans), junctions)
    val g = d.grid?.takeIf { it.ys.size == rows + 1 && it.xs.size == cols + 1 }
    val m = meshFromGrid(g?.ys ?: evenLines(d.rect.y1, d.rect.y0, rows), g?.xs ?: evenLines(d.rect.x0, d.rect.x1, cols), junctions, radius)
    return rectifyMesh(Mesh(m.vertices, g?.spans ?: emptyList()), junctions)
}

/** Boxes of the content near the draft that the setup shows coloured by the cell it falls in. */
fun setupContent(d: SetupDraft, model: PageModel): List<Rect> {
    val r = d.rect
    fun near(b: Rect) = b.x1 >= r.x0 - 20 && b.x0 <= r.x1 + 20 && b.y1 >= r.y0 - 20 && b.y0 <= r.y1 + 20
    return (
        model.textBoxes.flatMap { b -> b.runs.map { it.bbox } } +
            model.tables.flatMap { t -> t.cells.flatMap { it.runBoxes.orEmpty() } } +
            model.backgrounds.filter { it.color == null }.map { it.bbox }
        ).filter(::near)
}

/**
 * What a scanned table measures before defineTable: the region (cut by the band the server crops cells by, clear of
 * blurred borders) and each cell interior, null for covered cells.
 */
class LookCells(val region: Rect, val cells: List<List<Rect?>>)

fun lookCells(mesh: Mesh, borderWidth: Double): LookCells {
    val (ys, xs) = meshLines(mesh)
    val pad = borderWidth / 2 + Math.max(1.0, borderWidth / 2)
    val cells = (0 until ys.size - 1).map { r ->
        (0 until xs.size - 1).map { c ->
            val a = cellAnchor(mesh.spans, r, c)
            if (a.row != r || a.col != c) null else Rect(xs[c] + pad, ys[r + a.rowSpan] + pad, xs[c + a.colSpan] - pad, ys[r] - pad)
        }
    }
    return LookCells(Rect(xs[0] - pad, ys.last() - pad, xs.last() + pad, ys[0] + pad), cells)
}

/** The defineTable op the setup confirms; `look` for a scanned table. */
fun defineTableOp(d: SetupDraft, mesh: Mesh, borderWidth: Double, headerRows: Int, look: Look?): Json {
    val rows = mesh.vertices.size - 1
    return Json.obj(
        "type" to Json.Str("defineTable"), "tableId" to Json.Str(d.tableId), "pageIndex" to Json.Num(d.pageIndex.toDouble()),
        "vertices" to Json.Arr(mesh.vertices.map { row -> Json.Arr(row.map { Json.obj("x" to Json.Num(it.x), "y" to Json.Num(it.y), "snapped" to Json.Bool(it.snapped)) }) }),
        "spans" to Json.Arr(mesh.spans.map { it.toJson() }), "borderWidth" to Json.Num(borderWidth),
        "headerRows" to Json.Num(Math.min(headerRows, rows).toDouble()), "origin" to Json.Str(if (d.raster != null) "raster" else "vector"),
        "raster" to look?.let { l ->
            Json.obj(
                "paper" to l.paper.toJson(), "ink" to l.ink?.toJson(),
                "fills" to Json.Arr(l.fills.map { row -> Json.Arr(row.map { it.toJsonOrNull() }) }),
                "inkBoxes" to Json.Arr(l.inkBoxes.map { row -> Json.Arr(row.map { it?.toJson() ?: Json.Null }) }),
            )
        },
    )
}

/** The Table tool is off once content moved: defineTable coordinates refer to the original page, which no longer matches the view. */
fun gridLocked(ops: List<Json>): Boolean =
    ops.any { (it.obj["type"] as? Json.Str)?.value in setOf("moveElement", "tableInsertRow", "tableDeleteRow", "tableInsertCol", "tableDeleteCol", "resizeTable") }

/** Smallest row height or column width the overlay lets a border drag reach. */
const val MIN_CELL = 4.0

/** Smallest size of a row / column: cells holding an image or scanned ink can't get smaller than it (neither is ever scaled). */
fun minCellSize(t: Table, row: Boolean, i: Int): Double =
    t.cells.filter { c -> c.minSize != null && if (row) c.row == i && (c.rowSpan ?: 1) == 1 else c.col == i && (c.colSpan ?: 1) == 1 }
        .fold(MIN_CELL) { m, c -> Math.max(m, if (row) c.minSize!!.height else c.minSize!!.width) }

/** Row heights (or column widths) after dragging border `index` (1 = below the first row / right of the first column) by a page delta. */
fun borderSizes(t: Table, row: Boolean, index: Int, delta: Double): List<Double> {
    val (ys, xs) = gridOf(t)
    return if (row) ys.drop(1).mapIndexed { i, y -> Math.max(minCellSize(t, true, i), ys[i] - y - if (i == index - 1) delta else 0.0) }
    else xs.drop(1).mapIndexed { i, x -> Math.max(minCellSize(t, false, i), x - xs[i] + if (i == index - 1) delta else 0.0) }
}

class CellPick(val tableId: String, val row: Int, val col: Int)

/** Cell `delta` steps away in reading order, clamped to the table. */
fun stepCell(model: PageModel, c: CellPick, delta: Int): CellPick {
    val t = model.tables.firstOrNull { it.id == c.tableId } ?: return c
    val n = t.cols.size
    val i = Math.min(t.rows.size * n - 1, Math.max(0, c.row * n + c.col + delta))
    return CellPick(c.tableId, i / n, i % n)
}

/** What the server uses for a cell's unset fields; for a scanned cell the measured ink and a size from its column's tallest ink line. */
class CellAuto(val fontFamily: String?, val fontSize: Double?, val color: Color, val background: Color?)

fun cellAuto(t: Table, c: Cell): CellAuto {
    val look = t.setup?.takeIf { it.origin == "raster" }?.raster
    val boxes = look?.inkBoxes.orEmpty()
    val hr = t.setup?.headerRows ?: 0
    val inCol = boxes.flatMapIndexed { r, row -> listOfNotNull(row.getOrNull(c.col)?.takeIf { (r < hr) == (c.row < hr) }?.let { inkFontSize(it) }) }
    val sizes = inCol.ifEmpty { boxes.flatten().filterNotNull().map { inkFontSize(it) } }
    return CellAuto(
        if (look != null) "Helvetica" else null, sizes.maxOrNull(), look?.ink ?: Color("gray", listOf(0.0)),
        c.fill ?: if (look != null) look.fills?.getOrNull(c.row)?.getOrNull(c.col) else null,
    )
}

/** The page that a table's cell is on, and the cell. */
fun cellOf(pages: List<PageModel>, ref: CellPick): Pair<Table, Cell>? {
    for (p in pages) {
        val t = p.tables.firstOrNull { it.id == ref.tableId } ?: continue
        return t to (t.cells.firstOrNull { it.row == ref.row && it.col == ref.col } ?: return null)
    }
    return null
}

/** The uncovered cell at page point (x, y) of `model`. */
fun cellAtPoint(model: PageModel, x: Double, y: Double): Pair<Table, Cell>? {
    for (t in model.tables) {
        val c = t.cells.firstOrNull { it.covered != true && x >= it.bbox.x0 && x <= it.bbox.x1 && y >= it.bbox.y0 && y <= it.bbox.y1 }
        if (c != null) return t to c
    }
    return null
}
