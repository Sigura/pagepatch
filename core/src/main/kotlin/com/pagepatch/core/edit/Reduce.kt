package com.pagepatch.core.edit

import com.pagepatch.core.Color
import com.pagepatch.core.PdfError
import com.pagepatch.core.Rect
import com.pagepatch.core.model.CellSpan
import com.pagepatch.core.model.MinSize
import com.pagepatch.core.model.PageModel
import com.pagepatch.core.model.Table
import com.pagepatch.core.model.TableDefinition
import com.pagepatch.core.model.TextBox
import com.pagepatch.core.model.cellAnchor
import com.pagepatch.core.model.headerRowsOf
import com.pagepatch.core.model.setupError
import com.pagepatch.core.model.spansDeleteCol
import com.pagepatch.core.model.spansDeleteRow
import com.pagepatch.core.model.spansInsertCol
import com.pagepatch.core.model.spansInsertRow
import com.pagepatch.core.model.zebraRows

/** Port of edit/reduce.ts. */

/** setTextStyle overrides; `lineSpacing` is the baseline distance as a multiple of the font size. */
class TextStyle(val color: Color? = null, val align: String? = null, val lineSpacing: Double? = null, val background: EditOp.Background = EditOp.Background.Unset) {
    /** `{ ...this, ...other }` with the keys `other` sets. */
    fun merge(other: TextStyle) = TextStyle(
        other.color ?: color, other.align ?: align, other.lineSpacing ?: lineSpacing,
        if (other.background is EditOp.Background.Unset) background else other.background,
    )
}

class BoxEdit(
    val boxId: String,
    val pageIndex: Int,
    var deleted: Boolean = false,
    /** Replacement text (lines split by \n); null = the original text. */
    var text: String? = null,
    var overflow: String? = null,
    /** Translation in user space (moveElement, or the reflow under a table that changed height). */
    var dx: Double = 0.0,
    var dy: Double = 0.0,
    /** New wrap width in user space (moveElement resize). */
    var width: Double? = null,
    var height: Double? = null,
    var style: TextStyle? = null,
)

class AddedBox(
    val id: String,
    val pageIndex: Int,
    var bbox: Rect,
    var text: String,
    val fontSize: Double,
    val fontFamily: String?,
    var color: Color?,
    var align: String? = null,
    var lineSpacing: Double? = null,
    var background: EditOp.Background,
)

/**
 * `src` is the original cell the content came from (null for inserted cells). `edited`: set by setCellText (a scanned
 * cell then shows its new text, even when empty, instead of the scan). `style`/`background`: setCellText overrides.
 */
class CellState(
    var text: String,
    val src: CellRef?,
    val fill: Color?,
    var edited: Boolean = false,
    var style: CellStyle? = null,
    var background: EditOp.Background = EditOp.Background.Unset,
)

data class CellRef(val row: Int, val col: Int) {
    val key get() = "$row,$col"
}

class CellStyle(val fontFamily: String? = null, val fontSize: Double? = null, val color: Color? = null) {
    fun isEmpty() = fontFamily == null && fontSize == null && color == null
}

class TableEdit(
    val tableId: String,
    val pageIndex: Int,
    var deleted: Boolean,
    /** Row boundaries top→bottom and column boundaries left→right, before the move. */
    var ys: List<Double>,
    var xs: List<Double>,
    /** Text of a merged cell lives in its anchor (top-left) cell; covered cells stay empty. */
    val cells: MutableList<MutableList<CellState>>,
    var spans: List<CellSpan>,
    var headerRows: Int,
    /** Zebra fills of the repeating body rows (pattern), kept in step with column inserts and deletes. */
    val zebra: MutableList<MutableList<Color?>>?,
    var dx: Double,
    var dy: Double,
)

class EditState(val boxes: LinkedHashMap<String, BoxEdit>, val added: LinkedHashMap<String, AddedBox>, val tables: LinkedHashMap<String, TableEdit>)

/** defineTable setups by page (the last one per table wins); they redefine the table before any other op. */
fun tableDefinitions(ops: List<EditOp>): Map<Int, List<TableDefinition>> {
    val last = LinkedHashMap<String, EditOp.DefineTable>()
    ops.forEachIndexed { i, op ->
        if (op !is EditOp.DefineTable) return@forEachIndexed
        val d = op.definition
        setupError(d.vertices, d.spans, d.headerRows)?.let { throw PdfError(PdfError.Code.INVALID_EDIT, "Op $i: $it") }
        // A Map keeps the first insertion's place when a key is set again, as in JS.
        last[d.tableId] = op
    }
    val out = LinkedHashMap<Int, MutableList<TableDefinition>>()
    for (op in last.values) out.getOrPut(op.pageIndex) { ArrayList() }.add(op.definition)
    return out
}

fun tableBounds(ys: List<Double>, xs: List<Double>) = Rect(xs[0], ys[ys.size - 1], xs[xs.size - 1], ys[0])

/** Row a new row copies: the given row when it is a plain body row, else the nearest one (any row when there is none). */
private fun templateRow(t: TableEdit, index: Int): Int {
    val plain = zebraRows(t.cells.size, t.headerRows, t.spans)
    return plain.sortedWith { a, b -> (Math.abs(a - index) - Math.abs(b - index)).takeIf { it != 0 } ?: (b - a) }.firstOrNull() ?: index
}

internal fun initTable(orig: Table): TableEdit = TableEdit(
    orig.id, orig.pageIndex, false,
    orig.rows.map { it.y1 } + orig.rows[orig.rows.size - 1].y0,
    orig.cols.map { it.x0 } + orig.cols[orig.cols.size - 1].x1,
    orig.rows.map { r ->
        orig.cols.map { c ->
            val cell = orig.cells.first { it.row == r.index && it.col == c.index }
            CellState(cell.text, CellRef(r.index, c.index), cell.fill)
        }.toMutableList()
    }.toMutableList(),
    orig.cells.mapNotNull { c -> if ((c.rowSpan ?: 0) != 0 || (c.colSpan ?: 0) != 0) CellSpan(c.row, c.col, c.rowSpan ?: 1, c.colSpan ?: 1) else null },
    headerRowsOf(orig),
    orig.pattern?.zebra?.map { it.toMutableList() }?.toMutableList(),
    0.0, 0.0,
)

class CellMin(val min: MinSize, val image: Boolean)

/** The original cell's minimum size while the cell still shows that content (a scanned cell set with setCellText no longer shows its scan). */
fun cellMinSize(cell: CellState, orig: Table): CellMin? {
    val src = cell.src ?: return null
    val o = orig.cells.firstOrNull { it.row == src.row && it.col == src.col } ?: return null
    val min = o.minSize ?: return null
    if (cell.edited && o.images == null) return null
    return CellMin(min, o.images != null)
}

/** Narrowest width of column `c` (single-column cells only): the images or scanned ink its cells hold. */
private fun colMinWidth(t: TableEdit, orig: Table, c: Int): Double {
    var w = 0.0
    t.cells.forEachIndexed { r, row ->
        val a = cellAnchor(t.spans, r, c)
        val m = if (a.row == r && a.col == c && a.colSpan == 1) cellMinSize(row[c], orig) else null
        if (m != null) w = Math.max(w, m.min.width)
    }
    return w
}

/** `widths` scaled to sum to `total`, keeping each at least its `mins` entry (those at the minimum drop out of the scaling). Null when the minimums alone exceed `total`. */
private fun shrinkTo(widths: List<Double>, mins: List<Double>, total: Double): List<Double>? {
    if (mins.fold(0.0) { a, b -> a + b } > total + 0.01) return null
    val fixed = LinkedHashSet<Int>()
    while (true) {
        val free = total - fixed.fold(0.0) { s, c -> s + mins[c] }
        val rest = widths.foldIndexed(0.0) { c, s, w -> if (c in fixed) s else s + w }
        val out = widths.mapIndexed { c, w -> if (c in fixed) mins[c] else (w * free) / rest }
        val under = out.indices.firstOrNull { c -> c !in fixed && out[c] < mins[c] - 1e-9 } ?: return out
        fixed.add(under)
    }
}

/** Rejects a table state where a cell is smaller than the images or the scanned ink it holds (both are never scaled). */
private fun checkMinSizes(t: TableEdit, orig: Table, opIndex: Int) {
    t.cells.forEachIndexed { r, row ->
        row.forEachIndexed { c, cell ->
            val m = cellMinSize(cell, orig) ?: return@forEachIndexed
            val a = cellAnchor(t.spans, r, c)
            if (a.row != r || a.col != c) return@forEachIndexed
            val w = t.xs[c + a.colSpan] - t.xs[c]
            val h = t.ys[r] - t.ys[r + a.rowSpan]
            if (w < m.min.width - 0.01 || h < m.min.height - 0.01) {
                throw PdfError(
                    PdfError.Code.INVALID_EDIT,
                    "Op $opIndex: cell ${r + 1},${c + 1} holds ${if (m.image) "an image" else "scanned content"} and can't be smaller than " +
                        "${jsFixed(m.min.width, 1)} × ${jsFixed(m.min.height, 1)} pt (it would be ${jsFixed(w, 1)} × ${jsFixed(h, 1)} pt)",
                )
            }
        }
    }
}

/** True when the table renders differently from the original. */
fun tableChanged(t: TableEdit, orig: Table): Boolean {
    if (t.deleted || t.dx != 0.0 || t.dy != 0.0) return true
    if (t.ys.size != orig.rows.size + 1 || t.xs.size != orig.cols.size + 1) return true
    if (orig.rows.indices.any { t.ys[it] != orig.rows[it].y1 } || orig.cols.indices.any { t.xs[it] != orig.cols[it].x0 }) return true
    return t.cells.withIndex().any { (r, row) ->
        row.withIndex().any { (c, cell) ->
            val o = orig.cells.firstOrNull { it.row == r && it.col == c }
            o == null || cell.src?.row != r || cell.src.col != c || cell.text != o.text || (cell.edited && orig.setup?.origin == "raster") ||
                cell.style != null || cell.background !is EditOp.Background.Unset
        }
    }
}

private val CRLF = Regex("\r\n?")

fun reduceEdits(pages: List<PageModel>, ops: List<EditOp>): EditState {
    class Hit(val box: TextBox, val pageIndex: Int)
    val index = HashMap<String, Hit>()
    val tableIndex = HashMap<String, Table>()
    for (p in pages) {
        for (b in p.textBoxes) index[b.id] = Hit(b, p.pageIndex)
        for (t in p.tables) tableIndex[t.id] = t
    }
    val boxes = LinkedHashMap<String, BoxEdit>()
    val added = LinkedHashMap<String, AddedBox>()
    val tables = LinkedHashMap<String, TableEdit>()
    val removed = HashSet<String>()

    fun invalid(msg: String): Nothing = throw PdfError(PdfError.Code.INVALID_EDIT, msg)
    fun target(elementId: String, opIndex: Int): Pair<BoxEdit, TextBox> {
        val hit = index[elementId] ?: invalid("Op $opIndex: unknown element $elementId")
        val cur = boxes[elementId] ?: BoxEdit(elementId, hit.pageIndex)
        if (cur.deleted) invalid("Op $opIndex: element $elementId was deleted")
        return cur to hit.box
    }
    fun tableOf(tableId: String, opIndex: Int): TableEdit {
        if (tableId in removed) invalid("Op $opIndex: table $tableId was deleted")
        tables[tableId]?.let { return it }
        val orig = tableIndex[tableId] ?: invalid("Op $opIndex: unknown table $tableId")
        return initTable(orig).also { tables[tableId] = it }
    }
    fun checkIndex(n: Int, max: Int, what: String, opIndex: Int) {
        if (n >= max) invalid("Op $opIndex: $what $n is out of range ($max)")
    }

    ops.forEachIndexed { i, op ->
        when (op) {
            is EditOp.ReplaceText -> {
                val a = added[op.elementId]
                if (a != null) {
                    a.text = op.text.replace(CRLF, "\n")
                    return@forEachIndexed
                }
                val (cur, box) = target(op.elementId, i)
                if (box.runs.any { !it.decodable }) invalid("Op $i: ${op.elementId} contains text that can't be decoded, so it can't be edited")
                cur.text = op.text.replace(CRLF, "\n")
                if (op.overflow != null) cur.overflow = op.overflow
                boxes[op.elementId] = cur
            }
            is EditOp.AddTextBox -> {
                if (added.containsKey(op.id) || index.containsKey(op.id) || tableIndex.containsKey(op.id)) invalid("Op $i: element ${op.id} already exists")
                if (op.pageIndex >= pages.size) invalid("Op $i: page ${op.pageIndex} does not exist")
                added[op.id] = AddedBox(op.id, op.pageIndex, op.bbox, op.text.replace(CRLF, "\n"), op.fontSize, op.fontFamily, op.color, background = op.background)
            }
            is EditOp.DeleteElement -> {
                if (added.remove(op.elementId) != null) return@forEachIndexed
                if (tableIndex.containsKey(op.elementId)) {
                    tableOf(op.elementId, i).deleted = true
                    removed.add(op.elementId)
                    return@forEachIndexed
                }
                val (cur, _) = target(op.elementId, i)
                cur.deleted = true
                cur.text = null
                boxes[op.elementId] = cur
            }
            is EditOp.MoveElement -> {
                val a = added[op.elementId]
                if (a != null) {
                    val w = op.width ?: (a.bbox.x1 - a.bbox.x0)
                    val h = op.height ?: (a.bbox.y1 - a.bbox.y0)
                    a.bbox = Rect(a.bbox.x0 + op.dx, a.bbox.y1 + op.dy - h, a.bbox.x0 + op.dx + w, a.bbox.y1 + op.dy)
                    if (op.background !is EditOp.Background.Unset) a.background = op.background
                    return@forEachIndexed
                }
                if (tableIndex.containsKey(op.elementId)) {
                    if (op.width != null || op.height != null) invalid("Op $i: tables are resized with resizeTable")
                    if (op.background !is EditOp.Background.Unset) invalid("Op $i: tables have no text background")
                    val t = tableOf(op.elementId, i)
                    t.dx += op.dx
                    t.dy += op.dy
                    return@forEachIndexed
                }
                val (cur, _) = target(op.elementId, i)
                cur.dx += op.dx
                cur.dy += op.dy
                if (op.width != null) cur.width = op.width
                if (op.height != null) cur.height = op.height
                if (op.background !is EditOp.Background.Unset) cur.style = (cur.style ?: TextStyle()).merge(TextStyle(background = op.background))
                boxes[op.elementId] = cur
            }
            is EditOp.SetTextStyle -> {
                val style = TextStyle(op.color, op.align, op.lineSpacing, op.background)
                val a = added[op.elementId]
                if (a != null) {
                    op.color?.let { a.color = it }
                    op.align?.let { a.align = it }
                    op.lineSpacing?.let { a.lineSpacing = it }
                    if (op.background !is EditOp.Background.Unset) a.background = op.background
                    return@forEachIndexed
                }
                val (cur, box) = target(op.elementId, i)
                // A fill underneath needs no new glyphs, so undecodable text can still get one.
                val restyled = op.color != null || op.align != null || op.lineSpacing != null
                if (restyled && box.runs.any { !it.decodable }) invalid("Op $i: ${op.elementId} contains text that can't be decoded, so it can't be restyled")
                cur.style = (cur.style ?: TextStyle()).merge(style)
                boxes[op.elementId] = cur
            }
            is EditOp.TableInsertRow -> {
                val t = tableOf(op.tableId, i)
                checkIndex(op.index, t.cells.size, "row", i)
                val at = if (op.above) op.index else op.index + 1
                val inHeader = at < t.headerRows
                val tmpl = if (inHeader) op.index else templateRow(t, op.index)
                val h = t.ys[tmpl] - t.ys[tmpl + 1]
                val rowSpans = t.spans.filter { it.row == tmpl && it.rowSpan == 1 }
                t.ys = t.ys.subList(0, at + 1) + t.ys.subList(at, t.ys.size).map { it - h }
                val spans = spansInsertRow(t.spans, at).toMutableList()
                // The new row copies the template row's merged cells where no taller merged cell runs through it.
                for (sp in rowSpans) {
                    val free = spans.none { o -> at >= o.row && at < o.row + o.rowSpan && sp.col < o.col + o.colSpan && o.col < sp.col + sp.colSpan }
                    if (free) spans.add(sp.copy(row = at))
                }
                t.spans = spans
                t.cells.add(at, t.cells[tmpl].map { CellState("", null, it.fill) }.toMutableList())
                if (inHeader) t.headerRows++
            }
            is EditOp.TableDeleteRow -> {
                val t = tableOf(op.tableId, i)
                checkIndex(op.index, t.cells.size, "row", i)
                if (t.cells.size == 1) invalid("Op $i: can't delete the last row; delete the table instead")
                val h = t.ys[op.index] - t.ys[op.index + 1]
                // A merged cell anchored in the deleted row keeps its content in the row under it.
                for (sp in t.spans) if (sp.row == op.index && sp.rowSpan > 1) t.cells[op.index + 1][sp.col] = t.cells[op.index][sp.col]
                t.ys = t.ys.subList(0, op.index + 1) + t.ys.subList(op.index + 2, t.ys.size).map { it + h }
                t.cells.removeAt(op.index)
                t.spans = spansDeleteRow(t.spans, op.index)
                if (op.index < t.headerRows) t.headerRows--
            }
            is EditOp.TableInsertCol -> {
                val t = tableOf(op.tableId, i)
                checkIndex(op.index, t.xs.size - 1, "column", i)
                val w = t.xs[op.index + 1] - t.xs[op.index]
                val at = if (op.left) op.index else op.index + 1
                val oldW = t.xs[t.xs.size - 1] - t.xs[0]
                t.xs = t.xs.subList(0, at + 1) + t.xs.subList(at, t.xs.size).map { it + w }
                val over = t.xs[t.xs.size - 1] + t.dx - pages[t.pageIndex].view.x1
                if (over > 0.01) {
                    if (!op.shrink) invalid("Op $i: the table would exceed the page width by ${jsFixed(over, 1)} pt; insert with fit 'shrink' to narrow the other columns")
                    if (w >= oldW) invalid("Op $i: the new column alone is as wide as the table")
                    // The other columns shrink proportionally so the table keeps its width (their text wraps), except that
                    // none gets narrower than the images or scanned ink it holds.
                    val orig = tableIndex.getValue(t.tableId)
                    val mins = t.cells[0].indices.map { colMinWidth(t, orig, it) }
                    val old = t.xs.drop(1).mapIndexed { c, x -> x - t.xs[c] }.filterIndexed { c, _ -> c != at }
                    val fitted = shrinkTo(old, mins, oldW - w)
                        ?: invalid("Op $i: the other columns can't shrink enough: their images or scanned content need ${jsFixed(mins.fold(0.0) { a, b -> a + b }, 1)} pt, ${jsFixed(oldW - w, 1)} pt are left")
                    val widths = fitted.subList(0, at) + w + fitted.subList(at, fitted.size)
                    t.xs = widths.runningFold(t.xs[0]) { x, cw -> x + cw }
                }
                // Row fills (e.g. a header band) extend into the new column.
                for (row in t.cells) row.add(at, CellState("", null, row[op.index].fill))
                t.zebra?.forEach { row -> row.add(at, row[op.index]) }
                t.spans = spansInsertCol(t.spans, at)
                checkMinSizes(t, tableIndex.getValue(t.tableId), i)
            }
            is EditOp.TableDeleteCol -> {
                val t = tableOf(op.tableId, i)
                checkIndex(op.index, t.xs.size - 1, "column", i)
                if (t.xs.size == 2) invalid("Op $i: can't delete the last column; delete the table instead")
                val w = t.xs[op.index + 1] - t.xs[op.index]
                t.xs = t.xs.subList(0, op.index + 1) + t.xs.subList(op.index + 2, t.xs.size).map { it - w }
                for (sp in t.spans) if (sp.col == op.index && sp.colSpan > 1) t.cells[sp.row][op.index + 1] = t.cells[sp.row][op.index]
                for (row in t.cells) row.removeAt(op.index)
                t.zebra?.forEach { it.removeAt(op.index) }
                t.spans = spansDeleteCol(t.spans, op.index)
            }
            is EditOp.SetCellText -> {
                val t = tableOf(op.tableId, i)
                checkIndex(op.row, t.cells.size, "row", i)
                checkIndex(op.col, t.xs.size - 1, "column", i)
                val anchor = cellAnchor(t.spans, op.row, op.col)
                val cell = t.cells[anchor.row][anchor.col]
                cell.text = op.text.replace(CRLF, "\n")
                cell.edited = true
                val prev = cell.style
                // `op.fontSize &&` in the reference: a size of 0 sets nothing.
                val style = CellStyle(
                    op.fontFamily?.takeIf { it.isNotEmpty() } ?: prev?.fontFamily,
                    op.fontSize?.takeIf { it != 0.0 && !it.isNaN() } ?: prev?.fontSize,
                    op.color ?: prev?.color,
                )
                if (!style.isEmpty()) cell.style = style
                if (op.background !is EditOp.Background.Unset) cell.background = op.background
            }
            is EditOp.ResizeTable -> {
                val t = tableOf(op.tableId, i)
                op.rowHeights?.let { hs ->
                    if (hs.size != t.cells.size) invalid("Op $i: expected ${t.cells.size} row heights")
                    t.ys = hs.runningFold(t.ys[0]) { y, h -> y - h }
                }
                op.colWidths?.let { ws ->
                    if (ws.size != t.xs.size - 1) invalid("Op $i: expected ${t.xs.size - 1} column widths")
                    t.xs = ws.runningFold(t.xs[0]) { x, w -> x + w }
                }
                checkMinSizes(t, tableIndex.getValue(t.tableId), i)
            }
            // Applied during page analysis (tableDefinitions); the table must exist by now.
            is EditOp.DefineTable -> if (!tableIndex.containsKey(op.definition.tableId)) invalid("Op $i: unknown table ${op.definition.tableId}")
            // Read by applyEdits itself (the flow, the arrangement) or applied before analysis (deskew).
            is EditOp.ArrangePages, is EditOp.SetPageFlow, is EditOp.TableContinuation, is EditOp.ScanLayout, is EditOp.DeskewPage, is EditOp.FillField,
            is EditOp.PlaceSignature, is EditOp.RemoveSignature, EditOp.FlattenForm -> {}
            is EditOp.Other -> throw PdfError(PdfError.Code.UNSUPPORTED, "Op $i: ${op.type} is not ported yet")
        }
    }

    tables.entries.removeAll { (id, t) -> !t.deleted && !tableChanged(t, tableIndex.getValue(id)) }

    boxes.entries.removeAll { (id, cur) ->
        val box = index.getValue(id).box
        !cur.deleted && cur.text == box.text && cur.overflow == null && cur.dx == 0.0 && cur.dy == 0.0 && cur.width == null && cur.height == null && cur.style == null
    }
    return EditState(boxes, added, tables)
}

/** Content under a table that moves with the change of the table's bottom edge (not with its move or deletion). */
class Reflow(val tableId: String, val pageIndex: Int, val area: Rect, val shift: Double)

/**
 * Shifts the text boxes and tables right under every table whose bottom edge changed (row inserts, deletes, growth)
 * by that change, and returns the areas so paths and images there can follow. Run it once, after row growth.
 */
fun reflowBelow(pages: List<PageModel>, state: EditState): List<Reflow> {
    val out = ArrayList<Reflow>()
    val index = pages.flatMap { p -> p.tables.map { it.id to it } }.toMap()
    for (t in state.tables.values.toList()) {
        if (t.deleted) continue
        val orig = index.getValue(t.tableId)
        val shift = tableBounds(t.ys, t.xs).y0 - orig.bbox.y0
        if (Math.abs(shift) < 0.01) continue
        out.add(Reflow(t.tableId, t.pageIndex, orig.bbox, shift))
        fun below(r: Rect) = r.y1 <= orig.bbox.y0 + 1
        val page = pages[t.pageIndex]
        for (b in page.textBoxes) {
            if (!below(b.bbox)) continue
            val cur = state.boxes[b.id] ?: BoxEdit(b.id, t.pageIndex)
            if (cur.deleted) continue
            cur.dy += shift
            state.boxes[b.id] = cur
        }
        for (o in page.tables) {
            if (o.id == t.tableId || !below(o.bbox)) continue
            val other = state.tables[o.id] ?: initTable(o)
            if (other.deleted) continue
            other.dy += shift
            state.tables[o.id] = other
        }
    }
    return out
}
