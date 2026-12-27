package com.pagepatch.editor

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pagepatch.AppState
import com.pagepatch.ui.res.*
import com.pagepatch.core.Rect
import com.pagepatch.core.edit.CellPick
import com.pagepatch.core.edit.MEASURE_PX_PER_PT
import com.pagepatch.core.edit.RegionPixels
import com.pagepatch.core.edit.SetupDraft
import com.pagepatch.core.edit.borderSizes
import com.pagepatch.core.edit.cellAtPoint
import com.pagepatch.core.edit.cellAuto
import com.pagepatch.core.edit.cellOf
import com.pagepatch.core.edit.defineTableOp
import com.pagepatch.core.edit.gridOf
import com.pagepatch.core.edit.initialMesh
import com.pagepatch.core.edit.lookCells
import com.pagepatch.core.edit.minCellSize
import com.pagepatch.core.edit.MIN_CELL
import com.pagepatch.core.edit.regionFrame
import com.pagepatch.core.edit.setupContent
import com.pagepatch.core.edit.setupDraft
import com.pagepatch.core.edit.setupJunctions
import com.pagepatch.core.edit.setupRulings
import com.pagepatch.core.edit.stepCell
import com.pagepatch.core.edit.touchPt
import com.pagepatch.core.json.Json
import com.pagepatch.core.model.Cell
import com.pagepatch.core.model.Mesh
import com.pagepatch.core.model.PageModel
import com.pagepatch.core.model.Point
import com.pagepatch.core.model.Table
import com.pagepatch.core.model.bandCheck
import com.pagepatch.core.model.cellAnchor
import com.pagepatch.core.model.cellAt
import com.pagepatch.core.model.changeCols
import com.pagepatch.core.model.changeRows
import com.pagepatch.core.model.mergeCells
import com.pagepatch.core.model.moveGridVertex
import com.pagepatch.core.model.placeContent
import com.pagepatch.core.model.rectifyMesh
import com.pagepatch.core.model.snapPoint
import com.pagepatch.core.model.splitCells
import com.pagepatch.core.model.toJson
import com.pagepatch.core.model.unsnappedVertices
import com.pagepatch.core.model.vertexVisible
import com.pagepatch.core.pixels.Pixels
import com.pagepatch.core.pixels.Region
import com.pagepatch.core.pixels.measureLook
import com.pagepatch.viewer.ViewerState
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val Violet = Color(0xFF7C3AED)
private val Sky = Color(0xFF0EA5E9)
private val Snapped = Color(0xFF16A34A)
private val Unsnapped = Color(0xFFEAB308)
private val Off = Color(0xFFDC2626)

/** The Table tool's setup of one table: Step 1 values, then the vertex mesh until Confirm. */
class Setup(val draft: SetupDraft, val model: PageModel) {
    val junctions = setupJunctions(draft, model)
    val rulings = setupRulings(draft, model)
    val content = setupContent(draft, model)
    var rows by mutableIntStateOf(draft.rows)
    var cols by mutableIntStateOf(draft.cols)
    var borderWidth by mutableDoubleStateOf(draft.borderWidth)
    var headerRows by mutableIntStateOf(draft.headerRows)
    var mesh by mutableStateOf<Mesh?>(null)
    /** Selected cells, inclusive: r0, c0, r1, c1. */
    var sel by mutableStateOf<IntArray?>(null)
    /** Selected vertex, row and column. */
    var vsel by mutableStateOf<Pair<Int, Int>?>(null)
    /** Taps extend the cell selection (Shift+click on the web). */
    var range by mutableStateOf(false)

    val step1Valid get() = rows >= 1 && cols >= 1 && borderWidth >= 0 && headerRows in 0..rows
}

/**
 * Tables in edit mode, from the web's TableOverlay and TableSetup: a selected cell with its toolbar, the cell being
 * typed, border drags, and the Table tool's setup. The ops go to `AppState` like every other edit.
 */
class TableTool(private val app: AppState, val editor: EditorState) {
    var cell by mutableStateOf<CellPick?>(null)
        private set
    var editing by mutableStateOf<CellPick?>(null)
        private set
    var cellText by mutableStateOf("")
    /** Fields of the cell style the user changed; `background` Json.Null = no fill. */
    var cellSize by mutableStateOf<Double?>(null)
    var cellColor by mutableStateOf<com.pagepatch.core.Color?>(null)
    var cellBackground by mutableStateOf<Json?>(null)
    var setup by mutableStateOf<Setup?>(null)
        private set
    /** A column insert that would pass the page edge, by that many points: the user chooses. */
    var colFit by mutableStateOf<Pair<Json, Double>?>(null)
    /** Vertex snapping radius, in viewport pixels; set by the UI from the density. */
    var radiusPx = 18.0
    private var added = 0

    fun table(id: String?): Table? = app.pages.orEmpty().firstNotNullOfOrNull { p -> p.tables.firstOrNull { it.id == id } }

    fun selectCell(ref: CellPick?) {
        cell = ref
        if (ref != null) editor.select(null)
    }

    fun clear() {
        cell = null
        editing = null
    }

    fun editCell(ref: CellPick) {
        val (_, c) = cellOf(app.pages.orEmpty(), ref) ?: return
        cell = ref
        editing = ref
        cellText = c.text
        cellSize = null
        cellColor = null
        cellBackground = null
    }

    private val styleChanged get() = cellSize != null || cellColor != null || cellBackground != null

    /** Done (or Tab to `next`): the typed text and changed style become a setCellText. */
    fun applyCell(next: CellPick? = null) {
        val ref = editing ?: return
        val (t, c) = cellOf(app.pages.orEmpty(), ref) ?: return cancelCell()
        val text = cellText
        // A scanned cell shows the scan until it is set, so committing it empty blanks it.
        val noop = text == c.text && !styleChanged && !(t.setup?.origin == "raster" && text.isEmpty())
        if (!noop) {
            app.edit(
                Json.obj(
                    "type" to Json.Str("setCellText"), "tableId" to Json.Str(t.id), "row" to Json.Num(c.row.toDouble()), "col" to Json.Num(c.col.toDouble()),
                    "text" to Json.Str(text), "fontSize" to cellSize?.let { Json.Num(it) }, "color" to cellColor?.toJson(), "background" to cellBackground,
                ),
            )
        }
        editing = null
        if (next != null) editCell(next) else cell = ref
    }

    fun nextCell(back: Boolean) {
        val ref = editing ?: return
        val model = app.pages.orEmpty().firstOrNull { p -> p.tables.any { it.id == ref.tableId } } ?: return
        val next = stepCell(model, ref, if (back) -1 else 1)
        // The cell after the edit is found again once the edit is applied: it may have moved.
        applyCell(next)
    }

    fun cancelCell() {
        editing = null
    }

    fun auto(t: Table, c: Cell) = cellAuto(t, c)

    /** Toolbar actions; a column past the page edge asks first. */
    fun run(op: Json) {
        val o = op.obj
        if (o["type"] == Json.Str("tableInsertCol")) {
            val t = table((o["tableId"] as Json.Str).value) ?: return
            val c = t.cols[(o["index"] as Json.Num).value.toInt()]
            val view = app.pages.orEmpty().getOrNull(t.pageIndex)?.view
            val by = t.bbox.x1 + (c.x1 - c.x0) - (view?.x1 ?: Double.POSITIVE_INFINITY)
            if (by > 0.01) {
                colFit = op to by
                return
            }
        }
        if (o["type"] == Json.Str("deleteElement")) clear()
        app.edit(op)
    }

    fun shrinkColumn() {
        val (op, _) = colFit ?: return
        colFit = null
        app.edit(Json.Obj(LinkedHashMap(op.obj).also { it["fit"] = Json.Str("shrink") }))
    }

    fun clearCellText() {
        val ref = cell ?: return
        val (t, c) = cellOf(app.pages.orEmpty(), ref) ?: return
        if (c.text.isNotEmpty()) app.edit(Json.obj("type" to Json.Str("setCellText"), "tableId" to Json.Str(t.id), "row" to Json.Num(c.row.toDouble()), "col" to Json.Num(c.col.toDouble()), "text" to Json.Str("")))
    }

    /** Taps on tables in the Select tool: the first selects a cell, a second on the same cell edits it. */
    fun tap(model: PageModel, x: Double, y: Double): Boolean {
        val (t, c) = cellAtPoint(model, x, y) ?: return false
        val ref = CellPick(t.id, c.row, c.col)
        if (cell?.let { it.tableId == ref.tableId && it.row == ref.row && it.col == ref.col } == true) editCell(ref) else selectCell(ref)
        return true
    }

    fun doubleTap(model: PageModel, x: Double, y: Double): Boolean {
        val (t, c) = cellAtPoint(model, x, y) ?: return false
        editCell(CellPick(t.id, c.row, c.col))
        return true
    }

    // Border drags and the move grip of the table with the selected cell.

    /** What a finger at viewport (x, y) grabs on the selected cell's table: the grip or a border, within `slop` px. */
    fun grab(v: ViewerState, x: Double, y: Double, slop: Double): Drag? {
        val t = table(cell?.tableId) ?: return null
        val grip = v.toViewport(t.pageIndex, t.bbox.x0, t.bbox.y1)
        if (hypot(x - (grip[0] - gripOffsetPx), y - (grip[1] - gripOffsetPx)) <= slop) return Drag(DragKind.TABLE_MOVE, t.id, t.pageIndex)
        val p = v.toPage(x, y, t.pageIndex) ?: return null
        val s = slop / v.layout.scale / 2
        if (p.x < t.bbox.x0 - s || p.x > t.bbox.x1 + s || p.y < t.bbox.y0 - s || p.y > t.bbox.y1 + s) return null
        val (ys, xs) = gridOf(t)
        // The nearest inner or outer border within reach.
        var best: Drag? = null
        var bd = s
        for (i in 1 until ys.size) abs(p.y - ys[i]).let { if (it <= bd) { bd = it; best = Drag(DragKind.ROW_BORDER, t.id, t.pageIndex, index = i) } }
        for (i in 1 until xs.size) abs(p.x - xs[i]).let { if (it <= bd) { bd = it; best = Drag(DragKind.COL_BORDER, t.id, t.pageIndex, index = i) } }
        return best
    }

    var gripOffsetPx = 20.0

    fun endGrab(d: Drag) {
        val t = table(d.id) ?: return
        if (hypot(d.dx, d.dy) < 0.05) return
        when (d.kind) {
            DragKind.TABLE_MOVE -> app.edit(Json.obj("type" to Json.Str("moveElement"), "elementId" to Json.Str(t.id), "dx" to Json.Num(d.dx), "dy" to Json.Num(d.dy)))
            DragKind.COL_BORDER -> app.edit(Json.obj("type" to Json.Str("resizeTable"), "tableId" to Json.Str(t.id), "colWidths" to Json.Arr(borderSizes(t, false, d.index, d.dx).map { Json.Num(it) })))
            DragKind.ROW_BORDER -> app.edit(Json.obj("type" to Json.Str("resizeTable"), "tableId" to Json.Str(t.id), "rowHeights" to Json.Arr(borderSizes(t, true, d.index, d.dy).map { Json.Num(it) })))
            else -> {}
        }
    }

    fun readout(d: Drag): Triple<String, Double, Double>? {
        val t = table(d.id) ?: return null
        val row = d.kind == DragKind.ROW_BORDER
        val size = borderSizes(t, row, d.index, if (row) d.dy else d.dx)[d.index - 1]
        return Triple(if (row) "row" else "col", size, minCellSize(t, row, d.index - 1))
    }

    // The Table tool's setup.

    private fun newId(): String = "t-n-" + System.currentTimeMillis().toString(36) + (added++).toString(36)

    /** A rectangle drawn (or a table tapped) in the Table tool: Step 1, with what detection proposes. */
    fun startSetup(v: ViewerState, model: PageModel, rect: Rect, clicked: Table?) {
        val id = newId()
        app.measure({ setupDraft(model, rect, clicked, id, { r -> regionOf(v, model.pageIndex, r) }) }) { setup = Setup(it, model) }
    }

    fun cancelSetup() {
        setup = null
    }

    private fun radius(v: ViewerState) = radiusPx / v.layout.scale

    fun step1(v: ViewerState) {
        val s = setup ?: return
        if (!s.step1Valid) return
        s.mesh = initialMesh(s.draft, s.rows, s.cols, s.junctions, radius(v))
    }

    fun update(m: Mesh) {
        val s = setup ?: return
        s.mesh = rectifyMesh(m, s.junctions)
        s.sel = null
        s.vsel = null
    }

    fun changeRow(v: ViewerState, delta: Int) {
        val s = setup ?: return
        val m = s.mesh ?: return
        update(changeRows(m, s.sel?.let { max(it[0], it[2]) } ?: (m.vertices.size - 2), delta, s.junctions, radius(v)))
    }

    fun changeCol(v: ViewerState, delta: Int) {
        val s = setup ?: return
        val m = s.mesh ?: return
        update(changeCols(m, s.sel?.let { max(it[1], it[3]) } ?: (m.vertices[0].size - 2), delta, s.junctions, radius(v)))
    }

    fun merge() {
        val s = setup ?: return
        val r = s.sel ?: return
        update(mergeCells(s.mesh ?: return, r[0], r[1], r[2], r[3]))
    }

    fun split(v: ViewerState) {
        val s = setup ?: return
        val r = s.sel ?: return
        update(splitCells(s.mesh ?: return, r[0], r[1], r[2], r[3], s.junctions, radius(v)))
    }

    fun reset(v: ViewerState) {
        val s = setup ?: return
        update(initialMesh(s.draft, s.rows, s.cols, s.junctions, radius(v)))
    }

    /** A tap on the mesh: the cell under it is selected, or the selection grows to it in range mode. */
    fun tapSetup(x: Double, y: Double) {
        val s = setup ?: return
        val m = s.mesh ?: return
        val a = cellAt(m, Point(x, y)) ?: return
        s.vsel = null
        val prev = s.sel
        s.sel = if (s.range && prev != null) intArrayOf(prev[0], prev[1], a.row + a.rowSpan - 1, a.col + a.colSpan - 1)
        else intArrayOf(a.row, a.col, a.row + a.rowSpan - 1, a.col + a.colSpan - 1)
    }

    /** The visible vertex within `slop` px of viewport (x, y). */
    fun vertexAt(v: ViewerState, x: Double, y: Double, slop: Double): Pair<Int, Int>? {
        val s = setup ?: return null
        val m = s.mesh ?: return null
        var best: Pair<Int, Int>? = null
        var bd = slop
        m.vertices.forEachIndexed { r, row ->
            row.forEachIndexed { c, p ->
                if (!vertexVisible(m, r, c)) return@forEachIndexed
                val q = v.toViewport(s.draft.pageIndex, p.x, p.y)
                val d = hypot(q[0] - x, q[1] - y)
                if (d <= bd) {
                    bd = d
                    best = r to c
                }
            }
        }
        return best
    }

    fun moveVertex(v: ViewerState, r: Int, c: Int, x: Double, y: Double, snap: Boolean) {
        val s = setup ?: return
        val m = s.mesh ?: return
        s.vsel = r to c
        val p = if (snap) snapPoint(Point(x, y), s.junctions, radius(v)).let { Point(it.x, it.y) } else Point(x, y)
        s.mesh = moveGridVertex(m, r, c, p, s.junctions)
    }

    /** Arrow keys on the selected vertex: 0.25 pt per press (2 pt with Shift), in screen direction whatever the page rotation. */
    fun nudgeVertex(v: ViewerState, ax: Int, ay: Int, shift: Boolean): Boolean {
        val s = setup ?: return false
        val m = s.mesh ?: return false
        val (r, c) = s.vsel ?: return false
        val pi = s.draft.pageIndex
        val o = v.toViewport(pi, 0.0, 0.0)
        val a = v.toPage(o[0], o[1], pi) ?: return false
        val b = v.toPage(o[0] + ax, o[1] + ay, pi) ?: return false
        val len = hypot(b.x - a.x, b.y - a.y)
        val step = if (shift) 2.0 else 0.25
        val p = m.vertices[r][c]
        s.mesh = moveGridVertex(m, r, c, Point(p.x + (b.x - a.x) / len * step, p.y + (b.y - a.y) / len * step), s.junctions)
        return true
    }

    /** Confirm: defineTable, with the colours a scanned table measures on a 4 px/pt render of its region. */
    fun confirm(v: ViewerState) {
        val s = setup ?: return
        val m = s.mesh ?: return
        val bw = s.borderWidth
        val hr = s.headerRows
        app.measure({
            if (s.draft.raster == null) null
            else {
                val lc = lookCells(m, bw)
                val reg = regionOf(v, s.draft.pageIndex, lc.region)
                measureLook(reg.region, reg.toPx, lc.cells)
            }
        }) { look ->
            setup = null
            app.edit(defineTableOp(s.draft, m, bw, hr, look))
            editor.chooseTool(Tool.SELECT)
        }
    }

    /** Esc and Back: the cell being typed, the vertex selection, the setup, then the selected cell. */
    fun escape(): Boolean {
        val s = setup
        when {
            editing != null -> cancelCell()
            colFit != null -> colFit = null
            s?.vsel != null -> s.vsel = null
            s?.sel != null -> s.sel = null
            s != null -> cancelSetup()
            cell != null -> cell = null
            else -> return false
        }
        return true
    }
}

/** A page region rendered for measuring, through the document's renderer. */
fun regionOf(v: ViewerState, pageIndex: Int, rect: Rect): RegionPixels = regionOf(v.document, pageIndex, rect, MEASURE_PX_PER_PT)

/** `rect` of page `pageIndex` rendered at `pxPerPt` for measuring; on the render thread. */
fun regionOf(document: com.pagepatch.document.ViewerDocument, pageIndex: Int, rect: Rect, pxPerPt: Double): RegionPixels {
    val g = document.geometry[pageIndex]
    val f = regionFrame(g.view, g.rotate.toDouble(), rect, pxPerPt)
    val w = max(1, f.width)
    val h = max(1, f.height)
    val bmp = document.renderer.renderRegion(pageIndex, f.pageWidth, f.pageHeight, f.left, f.top, w, h).asAndroidBitmap()
    val px = IntArray(w * h)
    bmp.getPixels(px, 0, w, 0, 0, w, h)
    bmp.recycle()
    return RegionPixels(Region(Pixels(px, w, h), f.toPage), f.toPx)
}

private fun viewRect(state: ViewerState, pageIndex: Int, r: Rect): androidx.compose.ui.geometry.Rect {
    val a = state.toViewport(pageIndex, r.x0, r.y0)
    val b = state.toViewport(pageIndex, r.x1, r.y1)
    return androidx.compose.ui.geometry.Rect(min(a[0], b[0]).toFloat(), min(a[1], b[1]).toFloat(), max(a[0], b[0]).toFloat(), max(a[1], b[1]).toFloat())
}

private fun hue(row: Int, col: Int) = Color.hsl((((row * 3 + col) * 47) % 360).toFloat(), 0.7f, 0.5f, 0.25f)

/** Table outlines, the selected cell, border and move previews, the toolbar and the setup. */
@Composable
fun TableOverlay(app: AppState, editor: EditorState, state: ViewerState) {
    val tables = editor.tables
    val pages = app.pages ?: return
    val density = androidx.compose.ui.platform.LocalDensity.current
    tables.radiusPx = with(density) { 6.dp.toPx() }.toDouble()
    tables.gripOffsetPx = with(density) { 20.dp.toPx() }.toDouble()
    val visible = state.layout.visiblePages(state.scrollY)
    val drag = editor.drag
    val setup = tables.setup
    Canvas(Modifier.fillMaxSize().testTag("table-overlay")) {
        for (i in visible) {
            val model = pages.getOrNull(i) ?: continue
            for (t in model.tables) {
                if (setup?.draft?.tableId == t.id) continue
                val moved = if (drag?.kind == DragKind.TABLE_MOVE && drag.id == t.id) Rect(t.bbox.x0 + drag.dx, t.bbox.y0 + drag.dy, t.bbox.x1 + drag.dx, t.bbox.y1 + drag.dy) else t.bbox
                val r = viewRect(state, i, moved)
                val outline = if (editor.tool == Tool.TABLE) Violet else Violet.copy(alpha = 0.5f)
                drawRect(outline, r.topLeft, r.size, style = Stroke(if (editor.tool == Tool.TABLE) 2f else 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 4f))))
                if (editor.tool == Tool.TABLE && setup == null) drawRect(Violet.copy(alpha = 0.08f), r.topLeft, r.size)
                val sel = tables.cell?.takeIf { it.tableId == t.id }
                if (sel != null) {
                    t.cells.firstOrNull { it.row == sel.row && it.col == sel.col }?.let { c ->
                        val cr = viewRect(state, i, c.bbox)
                        drawRect(Violet.copy(alpha = 0.15f), cr.topLeft, cr.size)
                        drawRect(Violet, cr.topLeft, cr.size, style = Stroke(2f))
                    }
                    // Borders that can be dragged.
                    val (ys, xs) = gridOf(t)
                    for (k in 1 until ys.size) {
                        val active = (drag?.kind == DragKind.ROW_BORDER && drag.id == t.id && drag.index == k)
                        val y = ys[k] + if (active) drag!!.dy else 0.0
                        val a = state.toViewport(i, xs[0], y)
                        val b = state.toViewport(i, xs.last(), y)
                        drawLine(Sky.copy(alpha = if (active) 1f else 0.35f), Offset(a[0].toFloat(), a[1].toFloat()), Offset(b[0].toFloat(), b[1].toFloat()), if (active) 3f else 2f)
                    }
                    for (k in 1 until xs.size) {
                        val active = (drag?.kind == DragKind.COL_BORDER && drag.id == t.id && drag.index == k)
                        val x = xs[k] + if (active) drag!!.dx else 0.0
                        val a = state.toViewport(i, x, ys[0])
                        val b = state.toViewport(i, x, ys.last())
                        drawLine(Sky.copy(alpha = if (active) 1f else 0.35f), Offset(a[0].toFloat(), a[1].toFloat()), Offset(b[0].toFloat(), b[1].toFloat()), if (active) 3f else 2f)
                    }
                }
            }
        }
        val s = setup
        val m = s?.mesh
        if (s != null && m == null) {
            val r = viewRect(state, s.draft.pageIndex, s.draft.rect)
            drawRect(Violet.copy(alpha = 0.10f), r.topLeft, r.size)
            drawRect(Violet, r.topLeft, r.size, style = Stroke(2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 4f))))
        }
        if (s != null && m != null) {
            val pi = s.draft.pageIndex
            fun pt(x: Double, y: Double) = state.toViewport(pi, x, y).let { Offset(it[0].toFloat(), it[1].toFloat()) }
            val v = m.vertices
            val rows = v.size - 1
            val cols = v[0].size - 1
            val sel = s.sel
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val a = cellAnchor(m.spans, r, c)
                    if (a.row != r || a.col != c) continue
                    val inSel = sel != null && r >= min(sel[0], sel[2]) && r <= max(sel[0], sel[2]) && c >= min(sel[1], sel[3]) && c <= max(sel[1], sel[3])
                    if (!inSel) continue
                    val tl = v[r][c]
                    val tr = v[r][c + a.colSpan]
                    val br = v[r + a.rowSpan][c + a.colSpan]
                    val bl = v[r + a.rowSpan][c]
                    val path = Path().apply {
                        pt(tl.x, tl.y).let { moveTo(it.x, it.y) }
                        for (q in listOf(tr, br, bl)) pt(q.x, q.y).let { lineTo(it.x, it.y) }
                        close()
                    }
                    drawPath(path, Sky.copy(alpha = 0.25f))
                }
            }
            for (b in s.content) {
                val (cell, bad) = placeContent(m, b, s.borderWidth)
                val r = viewRect(state, pi, b)
                if (cell != null) drawRect(hue(cell.row, cell.col), r.topLeft, r.size)
                if (bad) drawRect(Off, r.topLeft, r.size, style = Stroke(1.5f))
            }
            val zoom = state.layout.scale.toFloat()
            for (e in bandCheck(m, s.rulings, s.borderWidth)) {
                val a = pt(e.a.x, e.a.y)
                val b = pt(e.b.x, e.b.y)
                val color = when (e.status) { "ok" -> Violet; "off" -> Off; else -> Color(0xFF64748B) }
                if (e.status == "none") drawLine(color.copy(alpha = 0.6f), a, b, 2f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
                else drawLine(color.copy(alpha = 0.35f), a, b, max((s.borderWidth * zoom).toFloat(), 6f))
            }
            for (r in 0..rows) {
                for (c in 0..cols) {
                    if (!vertexVisible(m, r, c)) continue
                    val p = v[r][c]
                    val o = pt(p.x, p.y)
                    val active = s.vsel == (r to c)
                    drawCircle(if (p.snapped) Snapped else Unsnapped, 10f, o)
                    drawCircle(if (active) Sky else Color.White, 10f, o, style = Stroke(if (active) 5f else 3f))
                }
            }
        }
    }
    // Size and move readouts, in points.
    if (drag != null && (drag.kind == DragKind.ROW_BORDER || drag.kind == DragKind.COL_BORDER || drag.kind == DragKind.TABLE_MOVE)) {
        val t = tables.table(drag.id)
        if (t != null) {
            val r = viewRect(state, t.pageIndex, t.bbox)
            val text = if (drag.kind == DragKind.TABLE_MOVE) "x %.1f  y %.1f pt".format(t.bbox.x0 + drag.dx, t.bbox.y1 + drag.dy)
            else tables.readout(drag)!!.let { (axis, size, min) ->
                val why = if (t.setup?.origin == "raster") "ink" else "image"
                if (min > MIN_CELL && size <= min + 1e-6) stringResource(Res.string.table_size_min, axis, drag.index, "%.1f".format(size), "%.1f".format(min), why)
                else stringResource(Res.string.table_size_readout, axis, drag.index, "%.1f".format(size))
            }
            Text(
                text, color = Color.White, fontSize = 11.sp,
                modifier = Modifier.offset { IntOffset(r.left.roundToInt(), (r.top - 28.dp.toPx()).roundToInt()) }
                    .background(Color(0xDD202020), RoundedCornerShape(4.dp)).padding(4.dp, 1.dp).testTag("table-readout"),
            )
        }
    }
    val selTable = tables.table(tables.cell?.tableId)
    if (selTable != null && editor.tool == Tool.SELECT && tables.editing == null && drag == null) {
        val r = viewRect(state, selTable.pageIndex, selTable.bbox)
        val label = stringResource(Res.string.table_move_grip)
        // The grip: 48 dp to touch, drawn smaller, at the table's top-left corner; the drag itself goes through the pages' gestures.
        Box(
            Modifier.offset { IntOffset((r.left - 20.dp.toPx() - 24.dp.toPx()).roundToInt(), (r.top - 20.dp.toPx() - 24.dp.toPx()).roundToInt()) }
                .size(48.dp).testTag("table-handle").semantics { contentDescription = label },
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(14.dp).background(Violet, RoundedCornerShape(3.dp))) }
        CellToolbar(tables, selTable, tables.cell!!, r)
    }
    if (setup != null) SetupBar(tables, setup, state)
    tables.colFit?.let { (_, by) ->
        AlertDialog(
            onDismissRequest = { tables.colFit = null },
            modifier = Modifier.testTag("col-fit"),
            text = { Text(stringResource(Res.string.table_col_fit, "%.1f".format(by))) },
            confirmButton = { TextButton(onClick = tables::shrinkColumn, modifier = Modifier.testTag("prompt-shrink")) { Text(stringResource(Res.string.table_shrink)) } },
            dismissButton = { TextButton(onClick = { tables.colFit = null }, modifier = Modifier.testTag("prompt-cancel")) { Text(stringResource(Res.string.cancel)) } },
        )
    }
}

@Composable
private fun CellToolbar(tables: TableTool, t: Table, ref: CellPick, r: androidx.compose.ui.geometry.Rect) {
    val id = Json.Str(t.id)
    fun op(type: String, index: Int, position: String? = null) = Json.obj("type" to Json.Str(type), "tableId" to id, "index" to Json.Num(index.toDouble()), "position" to position?.let { Json.Str(it) })
    Surface(
        // Above the table, clear of the grip; below it when there is no room above, so it never covers the cells.
        Modifier.offset {
            val above = r.top - 20.dp.toPx() - 60.dp.toPx()
            IntOffset(max(0f, r.left).roundToInt(), (if (above >= 0) above else r.bottom + 8.dp.toPx()).roundToInt())
        }.testTag("table-toolbar"),
        shape = RoundedCornerShape(8.dp), tonalElevation = 3.dp, shadowElevation = 4.dp,
    ) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(Res.string.table_cell, ref.row + 1, ref.col + 1), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 6.dp))
            @Composable
            fun btn(label: String, desc: org.jetbrains.compose.resources.StringResource, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
                val d = stringResource(desc)
                TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag(tag).semantics { contentDescription = d }) { Text(label) }
            }
            btn("✎", Res.string.table_edit_cell, "cell-edit") { tables.editCell(ref) }
            btn("+↑", Res.string.table_row_above, "row-above") { tables.run(op("tableInsertRow", ref.row, "above")) }
            btn("+↓", Res.string.table_row_below, "row-below") { tables.run(op("tableInsertRow", ref.row, "below")) }
            btn("−row", Res.string.table_row_delete, "row-delete", t.rows.size >= 2) { tables.run(op("tableDeleteRow", ref.row)) }
            btn("+←", Res.string.table_col_left, "col-left") { tables.run(op("tableInsertCol", ref.col, "left")) }
            btn("+→", Res.string.table_col_right, "col-right") { tables.run(op("tableInsertCol", ref.col, "right")) }
            btn("−col", Res.string.table_col_delete, "col-delete", t.cols.size >= 2) { tables.run(op("tableDeleteCol", ref.col)) }
            btn("✕", Res.string.table_delete, "table-delete") { tables.run(Json.obj("type" to Json.Str("deleteElement"), "elementId" to id)) }
        }
    }
}

@Composable
private fun NumberField(tables: TableTool, label: String, value: String, tag: String, modifier: Modifier = Modifier, decimal: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number, imeAction = ImeAction.Next),
        modifier = modifier.typing(tables.editor).testTag(tag),
    )
}

/** Step 1 (rows, columns, border, header rows), then the mesh tools, docked at the top of the pages. */
@Composable
private fun SetupBar(tables: TableTool, s: Setup, state: ViewerState) {
    Surface(
        Modifier.padding(8.dp).widthIn(max = 720.dp).testTag(if (s.mesh == null) "setup-step1" else "setup-toolbar"),
        shape = RoundedCornerShape(8.dp), tonalElevation = 3.dp, shadowElevation = 6.dp,
    ) {
        val m = s.mesh
        if (m == null) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(Res.string.setup_step1), style = MaterialTheme.typography.titleSmall)
                var cols by remember(s) { mutableStateOf(s.cols.toString()) }
                var rows by remember(s) { mutableStateOf(s.rows.toString()) }
                var border by remember(s) { mutableStateOf(com.pagepatch.core.json.Json.Num(s.borderWidth).stringify()) }
                var header by remember(s) { mutableStateOf(s.headerRows.toString()) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(tables, stringResource(Res.string.setup_cols), cols, "setup-cols", Modifier.weight(1f)) { cols = it; it.toIntOrNull()?.let { n -> s.cols = n } }
                    NumberField(tables, stringResource(Res.string.setup_rows), rows, "setup-rows", Modifier.weight(1f)) { rows = it; it.toIntOrNull()?.let { n -> s.rows = n } }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(tables, stringResource(Res.string.setup_border), border, "setup-border", Modifier.weight(1f), decimal = true) { border = it; it.replace(',', '.').toDoubleOrNull()?.let { n -> s.borderWidth = n } }
                    NumberField(tables, stringResource(Res.string.setup_header), header, "setup-header", Modifier.weight(1f)) { header = it; it.toIntOrNull()?.let { n -> s.headerRows = n } }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = tables::cancelSetup, modifier = Modifier.heightIn(min = 48.dp).testTag("setup-cancel")) { Text(stringResource(Res.string.cancel)) }
                    TextButton(onClick = { tables.step1(state) }, enabled = s.step1Valid, modifier = Modifier.heightIn(min = 48.dp).testTag("setup-ok")) { Text(stringResource(Res.string.setup_next)) }
                }
            }
            return@Surface
        }
        val rows = m.vertices.size - 1
        val cols = m.vertices[0].size - 1
        val sel = s.sel
        val off = bandCheck(m, s.rulings, s.borderWidth).count { it.status == "off" }
        val yellow = unsnappedVertices(m)
        Column(Modifier.padding(4.dp)) {
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(Res.string.setup_size, rows, cols), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 6.dp))
                var border by remember(s) { mutableStateOf(Json.Num(s.borderWidth).stringify()) }
                var header by remember(s) { mutableStateOf(s.headerRows.toString()) }
                NumberField(tables, stringResource(Res.string.setup_border), border, "setup-border", Modifier.widthIn(max = 110.dp), decimal = true) { border = it; it.replace(',', '.').toDoubleOrNull()?.let { n -> s.borderWidth = max(0.0, n) } }
                NumberField(tables, stringResource(Res.string.setup_header), header, "setup-header", Modifier.widthIn(max = 90.dp).padding(start = 4.dp)) { header = it; it.toIntOrNull()?.let { n -> s.headerRows = max(0, n) } }
                @Composable
                fun btn(label: org.jetbrains.compose.resources.StringResource, tag: String, enabled: Boolean = true, onClick: () -> Unit) =
                    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag(tag)) { Text(stringResource(label)) }
                btn(Res.string.setup_row_add, "setup-row-add") { tables.changeRow(state, 1) }
                btn(Res.string.setup_row_join, "setup-row-join", rows >= 2) { tables.changeRow(state, -1) }
                btn(Res.string.setup_col_add, "setup-col-add") { tables.changeCol(state, 1) }
                btn(Res.string.setup_col_join, "setup-col-join", cols >= 2) { tables.changeCol(state, -1) }
                Row(Modifier.heightIn(min = 48.dp).clickable { s.range = !s.range }.padding(end = 8.dp).testTag("setup-range"), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = s.range, onCheckedChange = { s.range = it })
                    Text(stringResource(Res.string.setup_range))
                }
                btn(Res.string.setup_merge, "setup-merge", sel != null && (sel[0] != sel[2] || sel[1] != sel[3])) { tables.merge() }
                btn(Res.string.setup_split, "setup-split", sel != null) { tables.split(state) }
                btn(Res.string.setup_reset, "setup-reset") { tables.reset(state) }
                btn(Res.string.cancel, "setup-cancel") { tables.cancelSetup() }
                btn(Res.string.setup_confirm, "setup-confirm") { tables.confirm(state) }
            }
            if (off > 0) Text(stringResource(Res.string.setup_off_band, off), color = Off, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 6.dp).testTag("setup-warnings"))
            if (yellow.isNotEmpty()) {
                val list = yellow.take(8).joinToString(", ") { (r, c) -> "R${r + 1}C${c + 1}" } + if (yellow.size > 8) " +${yellow.size - 8}" else ""
                Text(stringResource(Res.string.setup_unsnapped, list), color = Color(0xFFB45309), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 6.dp))
            }
        }
    }
}

private val FILLS = listOf(
    listOf(1.0, 1.0, 1.0), listOf(0.95, 0.95, 0.95), listOf(1.0, 0.95, 0.8), listOf(0.85, 0.92, 1.0), listOf(0.86, 0.96, 0.86),
)
private val INKS = listOf(listOf(0.0, 0.0, 0.0), listOf(0.4, 0.4, 0.4), listOf(0.8, 0.1, 0.1), listOf(0.1, 0.4, 0.8))

/**
 * The cell being typed, docked above the keyboard like the text draft: the text, size, colour and fill. Done (or
 * Ctrl+Enter) applies, Tab goes to the next cell (Shift+Tab back), Esc drops it.
 */
@Composable
fun CellBar(app: AppState, tables: TableTool, modifier: Modifier = Modifier) {
    val ref = tables.editing ?: return
    val (t, c) = cellOf(app.pages.orEmpty(), ref) ?: return
    val auto = tables.auto(t, c)
    val focus = remember { FocusRequester() }
    LaunchedEffect(ref.tableId, ref.row, ref.col) { focus.requestFocus() }
    Surface(modifier.fillMaxWidth().imePadding(), tonalElevation = 6.dp, shadowElevation = 6.dp) {
        Column(Modifier.padding(8.dp)) {
            OutlinedTextField(
                value = tables.cellText,
                onValueChange = { tables.cellText = it },
                modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp).focusRequester(focus).testTag("cell-field")
                    .onPreviewKeyEvent { e ->
                        if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when {
                            e.key == Key.Enter && e.isCtrlPressed -> { tables.applyCell(); true }
                            e.key == Key.Tab -> { tables.nextCell(e.isShiftPressed); true }
                            e.key == Key.Escape -> { tables.cancelCell(); true }
                            else -> false
                        }
                    },
                label = { Text(stringResource(Res.string.table_cell_text, ref.row + 1, ref.col + 1)) },
            )
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                var size by remember(ref.tableId, ref.row, ref.col) { mutableStateOf(auto.fontSize?.let { "%.1f".format(it) } ?: "") }
                OutlinedTextField(
                    value = size, onValueChange = { size = it; it.replace(',', '.').toDoubleOrNull()?.takeIf { v -> v in 1.0..400.0 }?.let { v -> tables.cellSize = v } },
                    label = { Text(stringResource(Res.string.font_size)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { tables.applyCell() }),
                    modifier = Modifier.widthIn(max = 96.dp).testTag("cell-size"),
                )
                val ink = tables.cellColor ?: auto.color
                for (col in INKS) {
                    val chosen = ink.values == col || (ink.space == "gray" && col.all { it == ink.values[0] })
                    Box(
                        Modifier.size(48.dp).clickable { tables.cellColor = com.pagepatch.core.Color("rgb", col) }.padding(10.dp)
                            .background(Color(col[0].toFloat(), col[1].toFloat(), col[2].toFloat()), CircleShape)
                            .border(if (chosen) 3.dp else 1.dp, if (chosen) Sky else MaterialTheme.colorScheme.outline, CircleShape).testTag("cell-color:${col.joinToString(",")}"),
                    )
                }
                val bg: com.pagepatch.core.Color? = when (val b = tables.cellBackground) {
                    null -> auto.background
                    Json.Null -> null
                    else -> b.obj.let { o -> com.pagepatch.core.Color((o["space"] as Json.Str).value, (o["values"] as Json.Arr).items.map { it.num }) }
                }
                Row(Modifier.heightIn(min = 48.dp).testTag("cell-fill"), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = bg != null, onCheckedChange = { on -> tables.cellBackground = if (on) (auto.background ?: com.pagepatch.core.Color("gray", listOf(1.0))).toJson() else Json.Null })
                    Text(stringResource(Res.string.table_fill))
                }
                for (f in FILLS) {
                    val label = stringResource(Res.string.table_fill_colour)
                    Box(
                        Modifier.size(48.dp).clickable { tables.cellBackground = com.pagepatch.core.Color("rgb", f).toJson() }.padding(10.dp)
                            .background(Color(f[0].toFloat(), f[1].toFloat(), f[2].toFloat()), RoundedCornerShape(4.dp))
                            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp)).testTag("cell-fill-color:${f.joinToString(",")}")
                            .semantics { contentDescription = label },
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = tables::cancelCell, modifier = Modifier.heightIn(min = 48.dp).testTag("cell-cancel")) { Text(stringResource(Res.string.cancel)) }
                TextButton(onClick = { tables.nextCell(false) }, modifier = Modifier.heightIn(min = 48.dp).testTag("cell-next")) { Text(stringResource(Res.string.table_next_cell)) }
                TextButton(onClick = { tables.applyCell() }, modifier = Modifier.heightIn(min = 48.dp).testTag("cell-done")) { Text(stringResource(Res.string.done)) }
            }
        }
    }
}

/** Page rectangle of a drawn setup rectangle, rounded like every touch length. */
fun touchRect(a: com.pagepatch.core.viewer.PagePoint, b: com.pagepatch.core.viewer.PagePoint) =
    Rect(touchPt(min(a.x, b.x)), touchPt(min(a.y, b.y)), touchPt(max(a.x, b.x)), touchPt(max(a.y, b.y)))
