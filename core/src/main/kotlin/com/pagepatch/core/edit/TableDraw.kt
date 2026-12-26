package com.pagepatch.core.edit

import com.pagepatch.core.Color
import com.pagepatch.core.Matrix
import com.pagepatch.core.Rect
import com.pagepatch.core.content.StreamPatch
import com.pagepatch.core.invert
import com.pagepatch.core.model.BorderStroke
import com.pagepatch.core.model.BoxInternal
import com.pagepatch.core.model.Cell
import com.pagepatch.core.model.Col
import com.pagepatch.core.model.ImageItem
import com.pagepatch.core.model.InkBox
import com.pagepatch.core.model.Mesh
import com.pagepatch.core.model.MeshVertex
import com.pagepatch.core.model.PageAnalysis
import com.pagepatch.core.model.RasterLook
import com.pagepatch.core.model.Row
import com.pagepatch.core.model.RunInternal
import com.pagepatch.core.model.Table
import com.pagepatch.core.model.TableInternal
import com.pagepatch.core.model.TablePattern
import com.pagepatch.core.model.TableSetup
import com.pagepatch.core.model.TextBox
import com.pagepatch.core.model.cellAnchor
import com.pagepatch.core.model.edgeRole
import com.pagepatch.core.model.headerRowsOf
import com.pagepatch.core.model.inkFontSize
import com.pagepatch.core.model.meshEdges
import com.pagepatch.core.model.plainColor
import com.pagepatch.core.model.roleStrokes
import com.pagepatch.core.model.toJsonOrNull
import com.pagepatch.core.model.zebraRows
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfRef

/** Port of edit/tableDraw.ts: tables grow their rows to fit their text, then are drawn again. */

/** The layout a strategy choice gives, for measuring row growth. */
class ChosenLayout(val layout: BoxLayout, val strategy: String)

/** What table drawing needs from the page being edited (see applyEdits). */
class TableDrawContext(
    val doc: PdfDocument,
    val analyses: Map<Int, PageAnalysis>,
    /** Tables of every page's model, edited in place. */
    val tables: Map<Int, MutableList<Table>>,
    val warnings: MutableList<String>,
    val patchOf: (PageAnalysis, String) -> StreamPatch,
    val remove: (PageAnalysis, List<RunInternal>) -> Unit,
    val addTail: (Int, String) -> Unit,
    val choose: (PageAnalysis, BoxInternal, String, String?, Double?, LayoutStyle?) -> ChosenLayout,
    val place: (PageAnalysis, BoxInternal, String, String, PlaceOptions) -> Rect?,
    /** New text like addTextBox; `measure`: only lay it out (no report, nothing drawn). */
    val placeNew: (AddedBox, Boolean) -> TextBox?,
    val shiftOps: (PageAnalysis, String, Int, Int, Matrix, Double, Double) -> Unit,
    val imageDecoder: ImageDecoder?,
)

class PlaceOptions(
    val overflow: String? = null,
    val wrapWidth: Double? = null,
    val dx: Double,
    val dy: Double,
    val style: LayoutStyle? = null,
    val background: EditOp.Background = EditOp.Background.Unset,
    val onTop: Boolean = false,
)

private fun colorKey(c: Color?) = c.toJsonOrNull().stringify()

/** Fill of every cell: zebra rows take the pattern's fill by their place among the repeating rows, other cells keep their own. */
private fun cellFills(te: TableEdit): List<MutableList<Color?>> {
    val fills = te.cells.map { row -> row.map { it.fill }.toMutableList() }.toMutableList()
    val zebra = te.zebra
    if (!zebra.isNullOrEmpty()) zebraRows(te.cells.size, te.headerRows, te.spans).forEachIndexed { k, r -> fills[r] = zebra[k % zebra.size].toMutableList() }
    te.cells.forEachIndexed { r, row ->
        row.forEachIndexed { k, c ->
            when (val b = c.background) {
                is EditOp.Background.Fill -> fills[r][k] = b.color
                EditOp.Background.None -> fills[r][k] = null
                EditOp.Background.Unset -> {}
            }
        }
    }
    return fills
}

private class Run(val rank: Int, val ops: List<String>)

/**
 * Regenerated table drawing from the model and the border pattern: cell fills (merged cells as one rectangle), and
 * every grid line as runs of drawn edges with the stroke set of its role.
 */
private fun patternContent(ys: List<Double>, xs: List<Double>, te: TableEdit, pattern: TablePattern): Pair<String, String> {
    val out = arrayListOf("q")
    val rows = ys.size - 1
    val cols = xs.size - 1
    val mesh = Mesh(ys.map { y -> xs.map { x -> MeshVertex(x, y, true) } }, te.spans)
    val fills = cellFills(te)
    for (r in 0 until rows) {
        var c = 0
        while (c < cols) {
            val a = cellAnchor(te.spans, r, c)
            if (a.row != r || a.col != c) {
                c++
                continue
            }
            val fill = fills[r][c]
            var e = c + a.colSpan
            // Neighbouring plain cells with the same fill are painted as one rectangle.
            while (a.rowSpan == 1 && a.colSpan == 1 && e < cols && colorKey(fills[r][e]) == colorKey(fill) && cellAnchor(te.spans, r, e).rowSpan == 1 && cellAnchor(te.spans, r, e).colSpan == 1) e++
            if (fill != null) out.add("${colorOp(fill, false)} ${num(xs[c])} ${num(ys[r + a.rowSpan])} ${num(xs[e] - xs[c])} ${num(ys[r] - ys[r + a.rowSpan])} re f")
            c = e
        }
    }
    val fillOps = out.subList(1, out.size).toList()
    while (out.size > 1) out.removeAt(out.size - 1)
    fun role(dir: Char, line: Int) = edgeRole(dir, line, if (dir == 'h') rows else cols, te.headerRows)
    fun strokes(dir: Char, line: Int) = roleStrokes(pattern, role(dir, line))
    fun reach(list: List<BorderStroke>) = list.fold(0.0) { m, s -> Math.max(m, Math.abs(s.offset) + s.width / 2) }
    val drawn = meshEdges(mesh).map { "${it.dir}${it.row},${it.col}" }.toHashSet()
    // Inner lines first, the header separator next, the outer border on top, as tables are usually drawn.
    fun rank(r: String) = if (r == "bodyRow" || r == "innerVertical") 0 else if (r == "headerSeparator") 1 else 2
    val runs = ArrayList<Run>()
    fun paint(r: String, list: List<BorderStroke>, seg: (Double) -> String) = runs.add(Run(rank(r), list.map { s -> "${num(s.width)} w ${colorOp(s.color, true)} ${seg(s.offset)} S" }))
    // A run ending at a corner reaches over it by the other edge's half-thickness (a square corner); at a tee it stops
    // at the crossing line's centre, which the crossing line covers.
    fun hEnd(r: Int, k: Int): Double {
        val up = r > 0 && "v${r - 1},$k" in drawn
        val down = r < rows && "v$r,$k" in drawn
        return if (up != down) reach(strokes('v', k)) else 0.0
    }
    fun vEnd(c: Int, k: Int): Double {
        val left = c > 0 && "h$k,${c - 1}" in drawn
        val right = c < cols && "h$k,$c" in drawn
        return if (left != right) reach(strokes('h', k)) else 0.0
    }
    for (r in 0..rows) {
        var c = 0
        while (c < cols) {
            if ("h$r,$c" !in drawn) {
                c++
                continue
            }
            var e = c
            while (e < cols && "h$r,$e" in drawn) e++
            val x0 = xs[c] - hEnd(r, c)
            val x1 = xs[e] + hEnd(r, e)
            paint(role('h', r), strokes('h', r)) { o -> "${num(x0)} ${num(ys[r] + o)} m ${num(x1)} ${num(ys[r] + o)} l" }
            c = e
        }
    }
    for (c in 0..cols) {
        var r = 0
        while (r < rows) {
            if ("v$r,$c" !in drawn) {
                r++
                continue
            }
            var e = r
            while (e < rows && "v$e,$c" in drawn) e++
            val y0 = ys[r] + vEnd(c, r)
            val y1 = ys[e] - vEnd(c, e)
            paint(role('v', c), strokes('v', c)) { o -> "${num(xs[c] + o)} ${num(y0)} m ${num(xs[c] + o)} ${num(y1)} l" }
            r = e
        }
    }
    for (run in runs.sortedBy { it.rank }) out.addAll(run.ops)
    out.add("Q")
    val fillText = if (fillOps.isNotEmpty()) (listOf("q") + fillOps + "Q").joinToString("\n") else ""
    return fillText to out.joinToString("\n")
}

/**
 * How a cell's text sits in its cell on the original page: `ob` the cell, `pad` the horizontal padding kept on both
 * sides when wrapping, `h0` the laid-out text height, `leftU` the left end of its lines (user space).
 */
private class CellLook(val ob: Rect, val h: String, val v: String, val pad: Double, val h0: Double, val leftU: Double)

private fun hAlignOf(cell: Rect, x0: Double, x1: Double): String {
    val l = x0 - cell.x0
    val r = cell.x1 - x1
    if (Math.abs(l - r) <= 1) return "center"
    return if (r < l) "right" else "left"
}

private fun vAlignOf(cell: Rect, content: Rect): String {
    val top = cell.y1 - content.y1
    val bottom = content.y0 - cell.y0
    if (Math.abs(top - bottom) <= Math.max(1.0, 0.15 * (cell.y1 - cell.y0))) return "middle"
    return if (top < bottom) "top" else "bottom"
}

/** Translation that keeps content aligned in cell `nb` the way it sat in `ob`; `dh` = growth of the content height. */
private fun alignShift(h: String, v: String, ob: Rect, nb: Rect, dh: Double = 0.0): DoubleArray {
    val dx = when (h) { "left" -> nb.x0 - ob.x0; "right" -> nb.x1 - ob.x1; else -> (nb.x0 + nb.x1 - ob.x0 - ob.x1) / 2 }
    val dy = when (v) { "top" -> nb.y1 - ob.y1; "bottom" -> nb.y0 - ob.y0 + dh; else -> (nb.y0 + nb.y1 - ob.y0 - ob.y1) / 2 + dh / 2 }
    return doubleArrayOf(dx, dy)
}

private fun lineExtent(b: BoxInternal) = doubleArrayOf(b.runs.minOf { it.origin[0] }, b.runs.maxOf { it.end[0] })

/**
 * Padding, alignment and text height of a cell's original text. Horizontal alignment comes from the cells of the same
 * column (header and body apart) when their text lines up, else from the padding.
 */
private fun measureCell(ti: TableInternal, key: String): CellLook {
    val box = ti.cellBoxes.getValue(key)
    val (row, col) = key.split(",").map { it.toInt() }
    val cell = ti.table.cells.first { it.row == row && it.col == col }
    val ob = cell.bbox
    val l0 = layoutBox(box, box.text, null, originalEncoding(box))
    val content = if (l0.missing.isNotEmpty() || l0.reason != null) box.bbox else l0.bbox
    val (x0, x1) = lineExtent(box).let { it[0] to it[1] }
    val hr = headerRowsOf(ti.table)
    fun single(c: Cell) = c.covered != true && (c.colSpan ?: 1) == 1
    var h: String? = null
    if (single(cell)) {
        val peers = ti.table.cells.filter { c -> c.col == col && single(c) && (c.row < hr) == (row < hr) && ti.cellBoxes.containsKey("${c.row},${c.col}") }
        if (peers.size >= 2) {
            val offs = peers.map { c ->
                val e = lineExtent(ti.cellBoxes.getValue("${c.row},${c.col}"))
                doubleArrayOf(e[0] - c.bbox.x0, c.bbox.x1 - e[1], (e[0] + e[1] - c.bbox.x0 - c.bbox.x1) / 2)
            }
            fun spread(k: Int) = offs.maxOf { it[k] } - offs.minOf { it[k] }
            h = if (spread(0) <= 1) "left" else if (spread(1) <= 1) "right" else if (spread(2) <= 1) "center" else null
        }
    }
    val hh = h ?: if (box.lines.size > 1) (if (box.align == "justify") "left" else box.align) else hAlignOf(ob, x0, x1)
    val pad = Math.max(0.0, if (hh == "left") x0 - ob.x0 else if (hh == "right") ob.x1 - x1 else Math.min(x0 - ob.x0, ob.x1 - x1))
    return CellLook(ob, hh, vAlignOf(ob, content), pad, content.y1 - content.y0, x0)
}

/** New text without a style box to copy, or in a font or size set with setCellText: drawn like addTextBox, `textH` high in the cell. */
private class Fresh(val text: String, val fontFamily: String?, val fontSize: Double, val color: Color?, val align: String, val padH: Double, val padV: Double, val textH: Double, val v: String)

/** One anchor cell of a table edit: where its text style comes from and whether its text is laid out again. */
private class CellPlan(
    val r: Int,
    val c: Int,
    val text: String,
    /** Original cell the content came from (`row,col`). */
    val srcKey: String?,
    /** Box whose style the text uses: the cell's own, or a template cell's for inserted cells. */
    val box: BoxInternal?,
    val look: CellLook?,
    /** Own text, same width: the original glyphs are kept (moved when the cell moves). */
    val keep: Boolean,
    val relayout: Boolean,
) {
    var wrap: Double? = null
    var style: LayoutStyle? = null
    /** Height of the laid-out text, when it was laid out again. */
    var hNew: Double? = null
    /** Height the cell needs for its laid-out text, padding included. */
    var need: Double? = null
    var fresh: Fresh? = null
}

/** Font size for new text in a scanned cell: the largest estimated from the ink lines of its column (on its side of the header), else of the table. */
private fun scanTextSize(orig: Table, te: TableEdit, r: Int, c: Int): Double? {
    val setup = orig.setup
    val inks = if (setup?.origin == "raster") setup.raster?.inkBoxes else null
    inks ?: return null
    val header = r < te.headerRows
    val col = te.cells.withIndex().mapNotNull { (rr, row) ->
        val s = row.getOrNull(c)?.src
        val b: InkBox? = if (s != null && (rr < te.headerRows) == header) inks.getOrNull(s.row)?.getOrNull(s.col) else null
        b?.let { inkFontSize(it) }
    }
    val all = inks.flatten().mapNotNull { b -> b?.let { inkFontSize(it) } }
    return col.maxOrNull() ?: all.maxOrNull()
}

/** Cell whose text style an inserted cell uses: nearest with text in the same column (body rows for body cells), else in the same row, else any. */
private fun templateKey(ti: TableInternal, te: TableEdit, r: Int, c: Int): String? {
    fun withBox(rr: Int, cc: Int): String? {
        val s = te.cells.getOrNull(rr)?.getOrNull(cc)?.src ?: return null
        return if (ti.cellBoxes.containsKey(s.key)) s.key else null
    }
    fun byDistance(list: List<Pair<String, Int>>) = list.sortedBy { it.second }.firstOrNull()?.first
    val header = r < te.headerRows
    val inCol = te.cells.indices.mapNotNull { rr -> withBox(rr, c)?.takeIf { (rr < te.headerRows) == header }?.let { it to Math.abs(rr - r) } }
    val inRow = te.cells[r].indices.mapNotNull { cc -> withBox(r, cc)?.let { it to Math.abs(cc - c) } }
    return byDistance(inCol) ?: byDistance(inRow) ?: ti.cellBoxes.keys.firstOrNull()
}

private class RasterSource(val image: RasterImage, val orig: RasterGrid, val look: RasterLook, val borderWidth: Double)

/** Table emission: rows grow to fit their text (`growRows`, before the reflow), then each table is redrawn (`draw`). */
class TableDrawer(private val ctx: TableDrawContext) {
    private val looks = HashMap<String, CellLook>()
    private val plans = HashMap<String, List<CellPlan>>()

    private fun lookOf(ti: TableInternal, key: String) = looks.getOrPut("${ti.table.id}|$key") { measureCell(ti, key) }

    private fun internal(te: TableEdit): Pair<PageAnalysis, TableInternal> {
        val a = ctx.analyses.getValue(te.pageIndex)
        return a to a.tables.first { it.table.id == te.tableId }
    }

    private fun planTable(te: TableEdit): List<CellPlan> = plans.getOrPut(te.tableId) {
        val (a, ti) = internal(te)
        val out = ArrayList<CellPlan>()
        for (r in te.cells.indices) {
            for (c in 0 until te.xs.size - 1) {
                val span = cellAnchor(te.spans, r, c)
                if (span.row != r || span.col != c) continue
                val cell = te.cells[r][c]
                val nbW = te.xs[c + span.colSpan] - te.xs[c]
                val srcKey = cell.src?.key
                val own = srcKey?.let { ti.cellBoxes[it] }
                val styleKey = if (own != null) srcKey else if (cell.text.isNotEmpty()) templateKey(ti, te, r, c) else null
                val box = styleKey?.let { ti.cellBoxes[it] }
                val look = if (box != null) lookOf(ti, styleKey) else null
                val st = cell.style
                val widthChanged = look != null && Math.abs(nbW - (look.ob.x1 - look.ob.x0)) > 0.01
                val keep = own != null && cell.text == own.text && !widthChanged && st == null
                val fresh = cell.text.isNotEmpty() && (box == null || st?.fontFamily != null || st?.fontSize != null)
                val plan = CellPlan(r, c, cell.text, srcKey, box, look, keep, box != null && cell.text.isNotEmpty() && !keep && !fresh)
                // Font size never changes: the text wraps in the cell width (minus its padding) and the row grows.
                if (plan.relayout) {
                    val wrap = Math.max(1.0, nbW - 2 * look!!.pad)
                    plan.wrap = wrap
                    val align = if (look.h != "left") look.h else null
                    val fill = st?.color?.let { listOf(colorOp(it, false)) }
                    plan.style = if (align != null || fill != null) LayoutStyle(fill, align) else null
                    val chosen = ctx.choose(a, box!!, cell.text, null, wrap, plan.style)
                    if (chosen.strategy != "none") {
                        val hNew = chosen.layout.bbox.y1 - chosen.layout.bbox.y0
                        plan.hNew = hNew
                        plan.need = look.ob.y1 - look.ob.y0 - look.h0 + hNew
                    }
                } else if (fresh) {
                    val run0 = box?.runs?.get(0)
                    val fontFamily = st?.fontFamily ?: run0?.font?.cleanName
                    val fontSize = st?.fontSize ?: run0?.userSize ?: scanTextSize(ti.table, te, r, c) ?: Math.min(11.0, (te.ys[r] - te.ys[r + span.rowSpan]) * 0.6)
                    val color = st?.color ?: run0?.let { plainColor(it.fill) } ?: ti.table.setup?.raster?.ink
                    val align = look?.h ?: "left"
                    val padH = look?.pad ?: 3.0
                    val padV = if (look != null) Math.max(1.0, (look.ob.y1 - look.ob.y0 - look.h0) / 2) else 3.0
                    val m = ctx.placeNew(AddedBox("${te.tableId}:$r,$c", te.pageIndex, Rect(0.0, 0.0, Math.max(1.0, nbW - 2 * padH), 0.0), cell.text, fontSize, fontFamily, color, align, background = EditOp.Background.Unset), true)
                    val textH = if (m != null) -m.bbox.y0 else 0.0
                    plan.fresh = Fresh(cell.text, fontFamily, fontSize, color, align, padH, padV, textH, look?.v ?: "middle")
                    if (m != null) plan.need = textH + 2 * padV
                }
                out.add(plan)
            }
        }
        out
    }

    /** Rows grow to fit their cells' text (merged cells grow their last row), before anything below moves. */
    fun growRows(tables: Collection<TableEdit>) {
        for (te in tables) {
            if (te.deleted) continue
            val plan = planTable(te)
            val hs = te.ys.dropLast(1).mapIndexed { i, y -> y - te.ys[i + 1] }.toMutableList()
            for (multi in listOf(false, true)) {
                for (p in plan) {
                    val need = p.need ?: continue
                    val rowSpan = cellAnchor(te.spans, p.r, p.c).rowSpan
                    if ((rowSpan > 1) != multi) continue
                    val total = hs.subList(p.r, p.r + rowSpan).fold(0.0) { x, y -> x + y }
                    if (need > total + 0.01) hs[p.r + rowSpan - 1] += need - total
                }
            }
            te.ys = hs.runningFold(te.ys[0]) { y, h -> y - h }
        }
    }

    /** Resource name of image `im` in the page's own resources (registered under a free /TKImn name when it comes from a form). */
    private fun pageImageKey(a: PageAnalysis, im: ImageItem): String? {
        val info = a.interp.streams.getValue("page:${a.pageIndex}")
        if (im.streamId == info.id && im.name != null) return im.name
        return im.ref?.let { pageXObjectKey(a, it) }
    }

    private fun pageXObjectKey(a: PageAnalysis, ref: PdfRef): String {
        val info = a.interp.streams.getValue("page:${a.pageIndex}")
        val c = ctx.doc.context
        val res = info.resources ?: PdfDict(c).also {
            info.resources = it
            ctx.doc.page(a.pageIndex).node.set("Resources", it)
        }
        val dict = res.lookup("XObject") as? PdfDict ?: PdfDict(c).also { res.set("XObject", it) }
        dict.entries().firstOrNull { it.second === ref }?.let { return it.first.decodeText() }
        var n = 1
        while (dict.has(com.pagepatch.core.pdf.PdfName.of("TKIm$n"))) n++
        dict.set("TKIm$n", ref)
        return "TKIm$n"
    }

    /** The scan under a raster table (the topmost image covering it) and its grid, or null with a warning. */
    private fun rasterOf(a: PageAnalysis, orig: Table): RasterSource? {
        val setup = orig.setup
        if (setup?.origin != "raster") return null
        val b = orig.bbox
        val im = a.interp.images.filter { it.bbox.x0 <= b.x0 + 1 && it.bbox.x1 >= b.x1 - 1 && it.bbox.y0 <= b.y0 + 1 && it.bbox.y1 >= b.y1 - 1 }.maxByOrNull { it.seq }
        val key = im?.let { pageImageKey(a, it) }
        val look = setup.raster
        if (im == null || key == null || look == null) {
            ctx.warnings.add("Table ${orig.id} is set up as scanned, but ${if (look == null) "its paper colour was not measured" else "no scanned image covers it"}; it is drawn without the scan")
            return null
        }
        val grid = RasterGrid(
            listOf(orig.rows[0].y1) + orig.rows.map { it.y0 },
            listOf(orig.cols[0].x0) + orig.cols.map { it.x1 },
            setup.spans, setup.headerRows, setup.vertices.map { row -> row.map { it.snapped } },
        )
        val cropper = im.ref?.let { imageCropper(ctx.doc.context, it, im.ctm, ctx.imageDecoder) }
        val crop: ((Rect) -> ImagePiece?)? = cropper?.let { cut -> { src: Rect -> cut(src)?.let { piece -> ImagePiece(pageXObjectKey(a, piece.ref), piece.ctm) } } }
        return RasterSource(RasterImage(im.ctm, key, im.bbox, crop), grid, look, setup.borderWidth)
    }

    fun draw(tables: Collection<TableEdit>) {
        for (te in tables) {
            val (a, ti) = internal(te)
            val orig = ti.table
            val pageTables = ctx.tables.getValue(te.pageIndex)
            val tIdx = pageTables.indexOfFirst { it.id == te.tableId }
            val raster = rasterOf(a, orig)
            // Painting operators become `n`, so the ruling lines and fills disappear but the graphics state stays as it was.
            for (p in ti.paths) ctx.patchOf(a, p.streamId).replace[p.opEnd - 1] = "n"
            fun dropImage(im: ImageItem) { ctx.patchOf(a, im.streamId).replace[im.opIndex] = "" }
            if (te.deleted) {
                if (raster != null) ctx.addTail(te.pageIndex, rasterTableContent(RasterInput(raster.image, raster.orig, null, emptyList(), raster.borderWidth, raster.look, 0.0)))
                ctx.remove(a, ti.runs)
                for (list in ti.cellImages.values) list.forEach(::dropImage)
                pageTables.removeAt(tIdx)
                continue
            }
            val ys = te.ys.map { it + te.dy }
            val xs = te.xs.map { it + te.dx }
            val pattern = orig.pattern
            if (ti.paths.isNotEmpty() && pattern != null) {
                val (fills, borders) = patternContent(ys, xs, te, pattern)
                // Fills go where the table was painted, under the cell text that follows it in the stream; on top they would hide it.
                val first = ti.paths.reduce { p, q -> if (q.seq < p.seq) q else p }
                val inv = invert(first.ctm)
                if (fills.isNotEmpty() && inv != null) {
                    val pp = ctx.patchOf(a, first.streamId)
                    pp.insertBefore.getOrPut(first.opStart) { ArrayList() }.add("q ${inv.joinToString(" ") { precision12(it) }} cm\n$fills\nQ")
                } else if (fills.isNotEmpty()) ctx.addTail(te.pageIndex, fills)
                ctx.addTail(te.pageIndex, borders)
            }
            val nextGrid = RasterGrid(ys, xs, te.spans, te.headerRows)
            val anchors = te.cells.withIndex().flatMap { (r, row) ->
                row.withIndex().mapNotNull { (c, cell) ->
                    val s = cellAnchor(te.spans, r, c)
                    if (s.row == r && s.col == c) RasterCell(r, c, cell.src, cell.edited, cell.background) else null
                }
            }
            if (raster != null) {
                val belowShift = tableBounds(te.ys, te.xs).y0 - orig.bbox.y0
                ctx.addTail(te.pageIndex, rasterTableContent(RasterInput(raster.image, raster.orig, nextGrid, anchors, raster.borderWidth, raster.look, belowShift)))
            }
            fun origCell(key: String) = orig.cells.first { "${it.row},${it.col}" == key }
            fun cellRect(r: Int, c: Int) = Rect(xs[c], ys[r + 1], xs[c + 1], ys[r])
            val newCells = ArrayList<Cell>()
            val placedKeys = HashSet<String>()
            val fills = cellFills(te)
            val plan = planTable(te).associateBy { "${it.r},${it.c}" }

            for (r in te.cells.indices) {
                for (c in 0 until xs.size - 1) {
                    val span = cellAnchor(te.spans, r, c)
                    if (span.row != r || span.col != c) {
                        newCells.add(Cell(r, c, cellRect(r, c), "", emptyList(), null, covered = true))
                        continue
                    }
                    val p = plan.getValue("$r,$c")
                    val merged = span.rowSpan > 1 || span.colSpan > 1
                    val nb = Rect(xs[c], ys[r + span.rowSpan], xs[c + span.colSpan], ys[r])
                    val id = "${te.tableId}:$r,$c"
                    var runIds = emptyList<String>()
                    val own = p.srcKey?.let { ti.cellBoxes[it] }
                    p.srcKey?.let { placedKeys.add(it) }
                    val bg = te.cells[r][c].background
                    // Without a regenerated drawing, a set fill is painted at the end of the page, so the text goes on top of it.
                    val onTop = bg !is EditOp.Background.Unset && raster == null && !(ti.paths.isNotEmpty() && pattern != null)
                    if (bg is EditOp.Background.Fill && onTop) ctx.addTail(te.pageIndex, "q ${colorOp(bg.color, false)} ${num(nb.x0)} ${num(nb.y0)} ${num(nb.x1 - nb.x0)} ${num(nb.y1 - nb.y0)} re f Q")
                    val f = p.fresh
                    val look = p.look
                    if (f != null) {
                        val h = nb.y1 - nb.y0
                        val top = when (f.v) { "top" -> nb.y1 - f.padV; "bottom" -> nb.y0 + f.padV + f.textH; else -> nb.y1 - Math.max(f.padV, (h - f.textH) / 2) }
                        ctx.placeNew(AddedBox(id, te.pageIndex, Rect(nb.x0 + f.padH, nb.y0, nb.x1 - f.padH, top), f.text, f.fontSize, f.fontFamily, f.color, f.align, background = EditOp.Background.Unset), false)
                        if (own != null) ctx.remove(a, own.runs)
                    } else if (p.box != null && look != null && p.text.isNotEmpty()) {
                        val sh = alignShift(look.h, look.v, look.ob, nb, p.hNew?.let { it - look.h0 } ?: 0.0)
                        var dx = sh[0]
                        val dy = sh[1]
                        // Re-laid-out centred / right-aligned lines are placed in [leftU, leftU + wrap]; move that frame into the new cell.
                        if (p.relayout && look.h != "left") dx = if (look.h == "center") (nb.x0 + nb.x1) / 2 - (look.leftU + p.wrap!! / 2) else nb.x1 - look.pad - (look.leftU + p.wrap!!)
                        if (p.keep && !onTop && Math.abs(dx) < 1e-6 && Math.abs(dy) < 1e-6) runIds = own!!.runs.map { it.id }
                        else {
                            val o = if (p.relayout) PlaceOptions(wrapWidth = p.wrap, dx = dx, dy = dy, style = p.style, onTop = onTop) else PlaceOptions(dx = dx, dy = dy, onTop = onTop)
                            if (ctx.place(a, p.box, p.text, id, o) != null && own != null) ctx.remove(a, own.runs)
                        }
                    } else if (own != null) ctx.remove(a, own.runs)
                    // Images keep their size and move with their cell by its original alignment (a translation only).
                    val imgs = p.srcKey?.let { ti.cellImages[it] }
                    var images: List<Rect>? = null
                    var minSize: com.pagepatch.core.model.MinSize? = null
                    if (imgs != null) {
                        val src = origCell(p.srcKey)
                        val u = union(imgs.map { it.bbox })
                        val s = alignShift(hAlignOf(src.bbox, u.x0, u.x1), vAlignOf(src.bbox, u), src.bbox, nb)
                        if (Math.abs(s[0]) > 1e-6 || Math.abs(s[1]) > 1e-6) for (im in imgs) ctx.shiftOps(a, im.streamId, im.opIndex, im.opIndex, im.ctm, s[0], s[1])
                        images = imgs.map { shiftRect(it.bbox, s[0], s[1]) }
                        minSize = src.minSize
                    } else {
                        minSize = cellMinSize(te.cells[r][c], orig)?.min
                    }
                    newCells.add(
                        Cell(
                            r, c, nb, p.text, runIds, fills[r][c],
                            rowSpan = if (merged) span.rowSpan else null, colSpan = if (merged) span.colSpan else null,
                            images = images, minSize = minSize,
                        ),
                    )
                }
            }
            for ((key, box) in ti.cellBoxes) if (key !in placedKeys) ctx.remove(a, box.runs)
            for ((key, list) in ti.cellImages) if (key !in placedKeys) list.forEach(::dropImage)
            val setup = orig.setup
            // Ink boxes follow their cells into the new grid (crops are top-left anchored); rewritten and new cells have none.
            val look = if (setup?.origin == "raster") setup.raster else null
            val origInk = look?.inkBoxes
            val inkBoxes = origInk?.let { ink ->
                te.cells.mapIndexed { r, row ->
                    row.mapIndexed { c, cell ->
                        val src = cell.src
                        val b = if (src != null && !cell.edited) ink.getOrNull(src.row)?.getOrNull(src.col) else null
                        val nb = newCells.first { it.row == r && it.col == c }.bbox
                        if (b == null) null
                        else {
                            val ob = origCell(src!!.key).bbox
                            val s = shiftRect(Rect(b.x0, b.y0, b.x1, b.y1), nb.x0 - ob.x0, nb.y1 - ob.y1)
                            InkBox(s.x0, s.y0, s.x1, s.y1, b.line, b.ascent)
                        }
                    }
                }
            }
            // Fills as drawn, indexed by the new grid (covered cells take their anchor's).
            val rasterFills = look?.let { l ->
                te.cells.mapIndexed { r, row ->
                    row.indices.map { c ->
                        val s = cellAnchor(te.spans, r, c)
                        rasterCellFill(l, anchors, nextGrid, anchors.first { it.r == s.row && it.c == s.col })
                    }
                }
            }
            val newSetup = setup?.let { s ->
                val raster = look?.let { l -> l.with(rasterFills!!, inkBoxes) }
                TableSetup(ys.map { y -> xs.map { x -> MeshVertex(x, y, true) } }, te.spans, s.borderWidth, te.headerRows, s.origin, raster ?: s.raster, s.keys)
            }
            pageTables[tIdx] = Table(
                orig.id, orig.pageIndex, Rect(xs[0], ys[ys.size - 1], xs[xs.size - 1], ys[0]),
                ys.dropLast(1).mapIndexed { i, y -> Row(i, ys[i + 1], y) },
                xs.dropLast(1).mapIndexed { i, x -> Col(i, x, xs[i + 1]) },
                newCells, orig.borderStyle, orig.bordered, orig.confidence, newSetup,
                pattern?.let { TablePattern(it.edges, it.junctions, te.zebra) },
            )
        }
    }
}
