package com.pagepatch.editor

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.pagepatch.AppState
import com.pagepatch.ui.res.*
import com.pagepatch.core.Color
import com.pagepatch.core.Rect
import com.pagepatch.core.apply
import com.pagepatch.core.edit.Match
import com.pagepatch.core.edit.StrategyReport
import com.pagepatch.core.edit.addTextOp
import com.pagepatch.core.edit.boxAt
import com.pagepatch.core.edit.duplicateOp
import com.pagepatch.core.edit.findMatches
import com.pagepatch.core.edit.moveOp
import com.pagepatch.core.edit.replaceOp
import com.pagepatch.core.edit.ringColor
import com.pagepatch.core.edit.snapRect
import com.pagepatch.core.edit.snapTargets
import com.pagepatch.core.edit.tappedBox
import com.pagepatch.core.edit.touchPt
import com.pagepatch.core.json.Json
import com.pagepatch.core.model.PageModel
import com.pagepatch.core.model.TextBox
import com.pagepatch.core.model.toJson
import com.pagepatch.core.viewer.pageToPixels
import com.pagepatch.viewer.ViewerState
import com.pagepatch.core.edit.CellPick
import com.pagepatch.core.forms.FieldType
import com.pagepatch.core.forms.FormField
import com.pagepatch.core.forms.Widget
import com.pagepatch.core.forms.stepField
import com.pagepatch.core.forms.widgetAt
import com.pagepatch.core.edit.stepCell
import com.pagepatch.core.invert
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class Tool { SELECT, ADD_TEXT, TABLE, SIGN }

enum class Sheet { NONE, INSPECTOR, CHANGES, FIND, FONTS, PAGES, SIGN }

/** The text being typed: an existing box (`boxId`), or new text to add at `bbox`. */
class TextDraft(val boxId: String?, val pageIndex: Int, val bbox: Rect, val original: String)

/** MOVE, RESIZE: the selected box; DRAW: new text or a table's setup rectangle; the rest: tables (TableTool). */
enum class DragKind { MOVE, RESIZE, DRAW, VERTEX, ROW_BORDER, COL_BORDER, TABLE_MOVE }

/**
 * A finger or pointer dragging: a box moved by (dx, dy) or resized to (width, height), or a rectangle drawn for new
 * text, all in page points. `guideX`/`guideY` are the snap lines in user space. `index`: the table border dragged
 * (1 = below the first row, right of the first column), or the vertex row with `col` its column.
 */
class Drag(
    val kind: DragKind,
    val id: String?,
    val pageIndex: Int,
    val dx: Double = 0.0,
    val dy: Double = 0.0,
    val rect: Rect? = null,
    val guideX: Double? = null,
    val guideY: Double? = null,
    val index: Int = 0,
    val col: Int = 0,
)


private const val NUDGE_QUIET_MS = 400L

private val MODIFIER_KEYS = setOf(
    androidx.compose.ui.input.key.Key.ShiftLeft, androidx.compose.ui.input.key.Key.ShiftRight,
    androidx.compose.ui.input.key.Key.CtrlLeft, androidx.compose.ui.input.key.Key.CtrlRight,
    androidx.compose.ui.input.key.Key.AltLeft, androidx.compose.ui.input.key.Key.AltRight,
    androidx.compose.ui.input.key.Key.MetaLeft, androidx.compose.ui.input.key.Key.MetaRight,
)
/**
 * Edit mode on top of the viewer, for a finger first: tap selects, a second tap edits, long-press opens the menu,
 * one finger on the selected box drags it. The ops go to `AppState`, which applies the whole list in core.
 * Distances in pixels (`slopPx`, `snapPx`) are set by the UI from the density.
 */
class EditorState(private val app: AppState, private val scope: CoroutineScope) : com.pagepatch.viewer.PageTouch {
    var tool by mutableStateOf(Tool.SELECT)
        private set
    /** Only fields can be filled: a dynamic XFA form, whose pages are laid out here. */
    val fillOnly get() = app.xfaForm
    var selected by mutableStateOf<String?>(null)
        private set
    var draft by mutableStateOf<TextDraft?>(null)
        private set
    var draftText by mutableStateOf("")
    var drag by mutableStateOf<Drag?>(null)
        private set
    var snapping by mutableStateOf(true)
    var sheet by mutableStateOf(Sheet.NONE)
    /** The long-press menu: the box and the viewport point it opened at. */
    var menu by mutableStateOf<Pair<String, androidx.compose.ui.geometry.Offset>?>(null)
        private set
    /** The box whose font strategy is shown. */
    var badge by mutableStateOf<String?>(null)
    var fontFamily by mutableStateOf("Helvetica")
    var fontSize by mutableDoubleStateOf(12.0)
    /** Outline the changed elements, deleted ones in red. */
    var showChanges by mutableStateOf(false)
    var confirmRevert by mutableStateOf(false)
    var query by mutableStateOf("")
    var replacement by mutableStateOf("")
    var matchIndex by mutableIntStateOf(0)
        private set
    /** A message for the user, as a string resource. */
    var message by mutableStateOf<org.jetbrains.compose.resources.StringResource?>(null)

    var slopPx = 24.0
    var snapPx = 5.0
    /** A text field of edit mode has the focus: plain keys type into it. */
    var typing by mutableStateOf(false)
    /** The list of keyboard shortcuts is open (`?`). */
    var help by mutableStateOf(false)
    private var nudgeJob: Job? = null
    private var added = 0
    val tables = TableTool(app, this)
    val signing = SignatureTool(app, this)
    /** The form field being filled (its name); text and choice fields show their input while it is set. */
    var field by mutableStateOf<String?>(null)
        private set
    var fieldText by mutableStateOf("")

    fun formField(name: String? = field): FormField? = app.fields.firstOrNull { it.name == name }

    /**
     * A tap on a widget fills a check box or radio button at once; a text or choice field opens its input. From
     * the keyboard (`widget` null) the field only takes the focus.
     */
    fun focusField(f: FormField, widget: Widget?) {
        applyDraft()
        tables.applyCell()
        select(null)
        tables.clear()
        if (f.readOnly) {
            field = null
            message = Res.string.field_read_only
            return
        }
        field = f.name
        when (f.type) {
            FieldType.CHECKBOX -> if (widget != null) app.fill(f.name, Json.Bool(f.value == null || f.value == FormField.OFF))
            FieldType.RADIO -> widget?.onState?.let { on -> if (on != f.value) app.fill(f.name, Json.Str(on)) }
            else -> fieldText = f.value.orEmpty()
        }
    }

    /** The focused field's new value, when it differs from the current one. */
    fun commitField(value: Json) {
        val f = formField() ?: return
        val now = if (f.type == FieldType.LIST) f.values.let { if (it.size == 1) Json.Str(it[0]) else Json.Arr(it.map { v -> Json.Str(v) }) } else Json.Str(f.value.orEmpty())
        if (value != now) app.fill(f.name, value)
    }

    fun closeField() {
        field = null
        typing = false
    }

    /** Tab and Shift+Tab through the fields in the file's order; a typed value is filled first. */
    private fun stepFieldFocus(back: Boolean) {
        formField()?.takeIf { it.type == FieldType.TEXT || it.type == FieldType.COMBO }?.let { commitField(Json.Str(fieldText)) }
        stepField(app.fields, field, back)?.let { focusField(it, null) }
    }

    /** Space on a focused check box toggles it; on a radio group it picks the next button. */
    private fun toggleField(): Boolean {
        val f = formField() ?: return false
        when (f.type) {
            FieldType.CHECKBOX -> app.fill(f.name, Json.Bool(f.value == null || f.value == FormField.OFF))
            FieldType.RADIO -> {
                val states = f.widgets.mapNotNull { it.onState }
                if (states.isEmpty()) return false
                app.fill(f.name, Json.Str(states[(states.indexOf(f.value) + 1) % states.size]))
            }
            else -> return false
        }
        return true
    }

    fun page(i: Int): PageModel? = app.pages?.getOrNull(i)

    fun boxOf(id: String?): Pair<PageModel, TextBox>? {
        if (id == null) return null
        for (p in app.pages.orEmpty()) p.textBoxes.firstOrNull { it.id == id }?.let { return p to it }
        return null
    }

    fun report(id: String): StrategyReport? = app.reports.lastOrNull { it.elementId == id }

    val matches: List<Match> by derivedStateOf { findMatches(app.pages.orEmpty(), query) }

    /** The Table tool is off once content moved (see core's gridLocked). */
    val gridLocked: Boolean by derivedStateOf { com.pagepatch.core.edit.gridLocked(app.history.ops) }

    fun chooseTool(t: Tool) {
        // A dynamic XFA form's pages are laid out here, not the file's: they are filled, never edited.
        if (fillOnly && t != Tool.SELECT) return
        applyDraft()
        tables.applyCell()
        tool = t
        selected = null
        menu = null
        tables.clear()
        if (t != Tool.TABLE) tables.cancelSetup() else message = Res.string.table_hint
        if (t == Tool.ADD_TEXT) sheet = Sheet.FONTS else if (sheet == Sheet.FONTS) sheet = Sheet.NONE
        signing.select(null)
        if (t == Tool.SIGN) {
            sheet = Sheet.SIGN
            app.refreshSavedSignatures()
        } else if (sheet == Sheet.SIGN) sheet = Sheet.NONE
    }

    /** A font for new text (and the size of its first run in the file); the picker closes, as the web's menu does. */
    fun pickFont(name: String, size: Double?) {
        fontFamily = name
        size?.let { fontSize = it }
        if (sheet == Sheet.FONTS) sheet = Sheet.NONE
    }

    fun select(id: String?) {
        selected = id
        if (id != null) tables.selectCell(null)
        menu = null
        if (id == null && sheet == Sheet.INSPECTOR) sheet = Sheet.NONE
    }

    override suspend fun gestures(scope: androidx.compose.ui.input.pointer.PointerInputScope, v: ViewerState) = scope.editGestures(this, v)

    override fun tap(v: ViewerState, x: Double, y: Double) {
        menu = null
        badge = null
        // As a click outside the box on the web: the text being typed is applied.
        if (draft != null) return applyDraft()
        if (tables.editing != null) return tables.applyCell()
        signing.select(null)
        if (tool == Tool.SIGN) return signing.tap(v, x, y)
        val p = v.toPage(x, y) ?: return select(null)
        if (tool == Tool.SELECT) {
            widgetAt(app.fields, p.pageIndex, p.x, p.y, slopPx / 4 / v.layout.scale)?.let { (f, w) -> return focusField(f, w) }
            if (field != null) return closeField()
        }
        val model = page(p.pageIndex) ?: return
        when (tool) {
            Tool.ADD_TEXT -> startNewText(model, tappedBox(model, touchPt(p.x), touchPt(p.y), fontSize))
            Tool.SIGN -> {}
            Tool.TABLE -> {
                val s = tables.setup
                if (s != null) {
                    val vx = tables.vertexAt(v, x, y, slopPx)
                    if (vx != null) s.vsel = vx
                    else if (s.draft.pageIndex == p.pageIndex) v.toPage(x, y, s.draft.pageIndex)?.let { q -> tables.tapSetup(q.x, q.y) }
                } else if (!app.busy) {
                    // A tap on a table sets it up as it is.
                    model.tables.firstOrNull { p.x >= it.bbox.x0 && p.x <= it.bbox.x1 && p.y >= it.bbox.y0 && p.y <= it.bbox.y1 }?.let { tables.startSetup(v, model, it.bbox, it) }
                }
            }
            Tool.SELECT -> {
                if (tables.tap(model, p.x, p.y)) return
                val b = boxAt(model, p.x, p.y, slopPx / v.layout.scale)
                when {
                    b == null && !model.editable -> { select(null); message = Res.string.page_scanned }
                    b == null -> select(null)
                    b.id == selected -> startEditing(b.id)
                    else -> select(b.id)
                }
            }
        }
    }

    /** A double tap edits the box under it, as a double-click on the web; elsewhere it is the viewer's zoom. */
    override fun doubleTap(v: ViewerState, x: Double, y: Double): Boolean {
        if (draft != null || tool != Tool.SELECT) return false
        val p = v.toPage(x, y) ?: return false
        if (tables.doubleTap(page(p.pageIndex) ?: return false, p.x, p.y)) return true
        val b = boxAt(page(p.pageIndex) ?: return false, p.x, p.y, slopPx / v.layout.scale) ?: return false
        startEditing(b.id)
        return true
    }

    /**
     * Edit-mode keys, as on the web: Ctrl+Z / Ctrl+Shift+Z / Ctrl+Y, Ctrl+S, Ctrl+F; Delete, Enter, Esc; arrows nudge
     * the selection by 1 pt (Shift: 10) or step through table cells, Tab and Shift+Tab go through the page's boxes,
     * V / T / B / G pick a tool and `?` lists the shortcuts. Plain keys are left to a focused text field.
     */
    fun press(key: androidx.compose.ui.input.key.Key, ctrl: Boolean, shift: Boolean, v: ViewerState? = null, char: Int = 0): Boolean {
        if (draft != null || tables.editing != null) return false
        // Fields: Tab moves on even from the field's input; Esc closes it; Space toggles a focused check box.
        if (field != null && !ctrl && key == androidx.compose.ui.input.key.Key.Tab) return true.also { stepFieldFocus(shift) }
        if (field != null && key == androidx.compose.ui.input.key.Key.Escape) return true.also { closeField() }
        if (field != null && !typing && key == androidx.compose.ui.input.key.Key.Spacebar && toggleField()) return true
        if (help) {
            if (key == androidx.compose.ui.input.key.Key.Escape || char == '?'.code) help = false
            return true
        }
        val arrow = when (key) {
            androidx.compose.ui.input.key.Key.DirectionLeft -> -1 to 0
            androidx.compose.ui.input.key.Key.DirectionRight -> 1 to 0
            androidx.compose.ui.input.key.Key.DirectionUp -> 0 to -1
            androidx.compose.ui.input.key.Key.DirectionDown -> 0 to 1
            else -> null
        }
        // Shift held for 10 pt steps is a key too: only other keys end a run of nudges.
        if (arrow == null && v != null && key !in MODIFIER_KEYS) flushNudge(v)
        if (!ctrl && typing && key != androidx.compose.ui.input.key.Key.Escape) return false
        if (arrow != null && v != null && !ctrl) {
            if (tables.nudgeVertex(v, arrow.first, arrow.second, shift)) return true
            if (moveCell(arrow.first + arrow.second * (tables.table(tables.cell?.tableId)?.cols?.size ?: 1))) return true
            if (nudge(v, arrow.first, arrow.second, shift)) return true
        }
        when {
            tables.cell != null && selected == null && (key == androidx.compose.ui.input.key.Key.Delete || key == androidx.compose.ui.input.key.Key.Backspace) -> tables.clearCellText()
            tables.cell != null && selected == null && key == androidx.compose.ui.input.key.Key.Enter -> tables.editCell(tables.cell!!)
            ctrl && key == androidx.compose.ui.input.key.Key.Z -> if (shift) app.redo() else app.undo()
            ctrl && key == androidx.compose.ui.input.key.Key.Y -> app.redo()
            ctrl && key == androidx.compose.ui.input.key.Key.S -> app.save()
            ctrl && key == androidx.compose.ui.input.key.Key.F -> sheet = Sheet.FIND
            ctrl -> return false
            signing.selected != null && (key == androidx.compose.ui.input.key.Key.Delete || key == androidx.compose.ui.input.key.Key.Backspace) -> signing.delete()
            key == androidx.compose.ui.input.key.Key.Delete || key == androidx.compose.ui.input.key.Key.Backspace -> if (selected != null) delete() else return false
            key == androidx.compose.ui.input.key.Key.Enter -> selected?.let { startEditing(it) } ?: return false
            key == androidx.compose.ui.input.key.Key.Escape -> return escape()
            key == androidx.compose.ui.input.key.Key.Tab && app.fields.isNotEmpty() && selected == null && tables.cell == null -> stepFieldFocus(shift)
            key == androidx.compose.ui.input.key.Key.Tab -> v?.let { tab(it, shift) } ?: return false
            char == '?'.code -> help = true
            tables.setup != null -> return false
            key == androidx.compose.ui.input.key.Key.V -> chooseTool(Tool.SELECT)
            key == androidx.compose.ui.input.key.Key.T -> chooseTool(Tool.ADD_TEXT)
            key == androidx.compose.ui.input.key.Key.B -> if (!gridLocked) chooseTool(Tool.TABLE) else return false
            key == androidx.compose.ui.input.key.Key.G -> chooseTool(Tool.SIGN)
            else -> return false
        }
        return true
    }

    /** A selected table cell (not being edited) moves by `delta` cells; false when none is selected. */
    private fun moveCell(delta: Int): Boolean {
        val c = tables.cell ?: return false
        if (selected != null || delta == 0) return false
        val model = app.pages.orEmpty().firstOrNull { p -> p.tables.any { it.id == c.tableId } } ?: return false
        tables.selectCell(stepCell(model, c, delta))
        return true
    }

    /**
     * The selected box moves 1 pt (10 with Shift) in the arrow's screen direction, whatever the page's rotation.
     * Presses in a row are shown as a drag and sent as one moveElement once they stop for 400 ms.
     */
    fun nudge(v: ViewerState, ax: Int, ay: Int, shift: Boolean): Boolean {
        if (tool != Tool.SELECT) return false
        val (model, box) = boxOf(selected) ?: return false
        val inv = invert(v.layout.pageMatrix(model.pageIndex)) ?: return false
        val step = (if (shift) 10.0 else 1.0) * v.layout.scale
        val o = apply(inv, 0.0, 0.0)
        val p = apply(inv, ax * step, ay * step)
        val d = drag?.takeIf { it.kind == DragKind.MOVE && it.id == box.id }
        drag = Drag(DragKind.MOVE, box.id, model.pageIndex, touchPt((d?.dx ?: 0.0) + p[0] - o[0]), touchPt((d?.dy ?: 0.0) + p[1] - o[1]))
        nudgeJob?.cancel()
        nudgeJob = scope.launch {
            delay(NUDGE_QUIET_MS)
            flushNudge(v)
        }
        return true
    }

    /** Sends the nudge waiting for its pause now. */
    fun flushNudge(v: ViewerState) {
        val job = nudgeJob ?: return
        nudgeJob = null
        job.cancel()
        if (drag?.kind == DragKind.MOVE) endDrag(v)
    }

    /** The next (or, `back`, previous) text box of the page in its reading order, selected; from the first when none is. */
    /**
     * Tab and Shift+Tab: the page's text boxes, then its tables. In a table they step through the cells and go on
     * to the next box or table after the last cell (before the first).
     */
    fun tab(v: ViewerState, back: Boolean) {
        val cell = tables.cell?.takeIf { selected == null }
        val model = (if (cell != null) app.pages.orEmpty().firstOrNull { p -> p.tables.any { it.id == cell.tableId } } else null)
            ?: page(boxOf(selected)?.first?.pageIndex ?: v.currentPage) ?: return
        if (cell != null) {
            val step = stepCell(model, cell, if (back) -1 else 1)
            if (step.row != cell.row || step.col != cell.col) return tables.selectCell(step)
        }
        val stops = model.textBoxes.map { it.id } + model.tables.map { it.id }
        if (stops.isEmpty()) return
        val i = stops.indexOf(cell?.tableId ?: selected)
        val next = when {
            i < 0 -> if (back) stops.size - 1 else 0
            else -> (i + (if (back) -1 else 1) + stops.size) % stops.size
        }
        if (tool != Tool.SELECT) chooseTool(Tool.SELECT)
        val table = model.tables.firstOrNull { it.id == stops[next] }
        if (table == null) return select(stops[next])
        select(null)
        tables.selectCell(if (back) CellPick(table.id, table.rows.size - 1, table.cols.size - 1) else CellPick(table.id, 0, 0))
    }

    override fun longPress(v: ViewerState, x: Double, y: Double) {
        if (draft != null) return
        val p = v.toPage(x, y) ?: return
        val model = page(p.pageIndex) ?: return
        val b = boxAt(model, p.x, p.y, slopPx / v.layout.scale) ?: return
        tool = Tool.SELECT
        selected = b.id
        menu = b.id to androidx.compose.ui.geometry.Offset(x.toFloat(), y.toFloat())
    }

    fun dismissMenu() {
        menu = null
    }

    /** Whether a finger put down at (x, y) drags something: the selected box, or a rectangle in the Add text tool. */
    fun dragKindAt(v: ViewerState, x: Double, y: Double): DragKind? {
        if (draft != null || app.busy || tables.editing != null) return null
        val p = v.toPage(x, y) ?: return null
        if (tool == Tool.ADD_TEXT) return if (page(p.pageIndex) != null) DragKind.DRAW else null
        if (tool == Tool.TABLE) {
            if (tables.setup == null) return if (page(p.pageIndex) != null) DragKind.DRAW else null
            val vx = tables.vertexAt(v, x, y, slopPx) ?: return null
            grabbed = Drag(DragKind.VERTEX, null, tables.setup!!.draft.pageIndex, index = vx.first, col = vx.second)
            return DragKind.VERTEX
        }
        tables.grab(v, x, y, slopPx)?.let { g ->
            grabbed = g
            return g.kind
        }
        val (model, box) = boxOf(selected) ?: return null
        if (model.pageIndex != p.pageIndex) return null
        val slop = slopPx / v.layout.scale
        val r = box.bbox
        return if (p.x >= r.x0 - slop && p.x <= r.x1 + slop && p.y >= r.y0 - slop && p.y <= r.y1 + slop) DragKind.MOVE else null
    }

    /** The drag from viewport point (x0, y0) to (x, y). */
    /** `free`: Alt is held, so nothing snaps. */
    fun dragTo(v: ViewerState, kind: DragKind, x0: Double, y0: Double, x: Double, y: Double, free: Boolean = false) {
        val snapping = snapping && !free
        menu = null
        when (kind) {
            DragKind.VERTEX -> {
                val g = grabbed ?: return
                val q = v.toPage(x, y, g.pageIndex) ?: return
                tables.moveVertex(v, g.index, g.col, q.x, q.y, snapping)
                drag = g
                return
            }
            DragKind.ROW_BORDER, DragKind.COL_BORDER, DragKind.TABLE_MOVE -> {
                val g = grabbed ?: return
                val a = v.toPage(x0, y0, g.pageIndex) ?: return
                val b = v.toPage(x, y, g.pageIndex) ?: return
                drag = Drag(kind, g.id, g.pageIndex, touchPt(b.x - a.x), touchPt(b.y - a.y), index = g.index)
                return
            }
            else -> {}
        }
        val start = v.toPage(x0, y0) ?: return
        val pageIndex = if (kind == DragKind.DRAW) start.pageIndex else boxOf(selected)?.first?.pageIndex ?: return
        val a = v.toPage(x0, y0, pageIndex) ?: return
        val b = v.toPage(x, y, pageIndex) ?: return
        val model = page(pageIndex) ?: return
        val tol = snapPx / v.layout.scale
        drag = when (kind) {
            DragKind.DRAW -> Drag(kind, null, pageIndex, rect = Rect(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y)).let { r ->
                Rect(touchPt(r.x0), touchPt(r.y0), touchPt(r.x1), touchPt(r.y1))
            })
            DragKind.MOVE -> {
                val box = boxOf(selected)!!.second
                var dx = b.x - a.x
                var dy = b.y - a.y
                val s = if (snapping) snapRect(Rect(box.bbox.x0 + dx, box.bbox.y0 + dy, box.bbox.x1 + dx, box.bbox.y1 + dy), snapTargets(model, box.id), tol) else null
                // A snapped axis keeps the exact distance to its target; a free one is rounded like any touch length.
                dx = if (s?.guideX != null) dx + s.dx else touchPt(dx)
                dy = if (s?.guideY != null) dy + s.dy else touchPt(dy)
                Drag(kind, box.id, pageIndex, dx, dy, guideX = s?.guideX, guideY = s?.guideY)
            }
            DragKind.VERTEX, DragKind.ROW_BORDER, DragKind.COL_BORDER, DragKind.TABLE_MOVE -> return
            DragKind.RESIZE -> {
                val box = boxOf(selected)!!.second
                val w = touchPt(max(10.0, box.bbox.x1 - box.bbox.x0 + b.x - a.x))
                val h = touchPt(max(6.0, box.bbox.y1 - box.bbox.y0 - (b.y - a.y)))
                Drag(kind, box.id, pageIndex, rect = Rect(box.bbox.x0, box.bbox.y1 - h, box.bbox.x0 + w, box.bbox.y1))
            }
        }
    }

    fun endDrag(v: ViewerState) {
        val d = drag ?: return
        drag = null
        val model = page(d.pageIndex) ?: return
        when (d.kind) {
            DragKind.MOVE -> if (abs(d.dx) >= 0.05 || abs(d.dy) >= 0.05) app.edit(moveOp(model, app.history.ops, d.id!!, d.dx, d.dy, ring(v, d.pageIndex)))
            DragKind.RESIZE -> {
                val r = d.rect!!
                app.edit(Json.obj("type" to Json.Str("moveElement"), "elementId" to Json.Str(d.id!!), "dx" to Json.Num(0.0), "dy" to Json.Num(0.0), "width" to Json.Num(r.x1 - r.x0), "height" to Json.Num(r.y1 - r.y0)))
            }
            DragKind.DRAW -> {
                val r = d.rect!!
                if (tool == Tool.TABLE) {
                    if (r.x1 - r.x0 >= 10 && r.y1 - r.y0 >= 10) tables.startSetup(v, model, r, null)
                    return
                }
                // Too small to be meant as a box: the size a tap makes.
                startNewText(model, if (r.x1 - r.x0 < 10 || r.y1 - r.y0 < 6) tappedBox(model, r.x0, r.y1, fontSize) else r)
            }
            DragKind.VERTEX -> {}
            DragKind.ROW_BORDER, DragKind.COL_BORDER, DragKind.TABLE_MOVE -> tables.endGrab(d)
        }
        grabbed = null
    }

    fun cancelDrag() {
        drag = null
        grabbed = null
    }

    /** The table border or grip a finger went down on. */
    private var grabbed: Drag? = null

    fun startResize() {
        drag = boxOf(selected)?.let { (m, b) -> Drag(DragKind.RESIZE, b.id, m.pageIndex, rect = b.bbox) }
    }

    fun startEditing(id: String) {
        val (model, box) = boxOf(id) ?: return
        if (box.runs.any { !it.decodable }) {
            message = Res.string.edit_undecodable
            return
        }
        menu = null
        selected = id
        draft = TextDraft(id, model.pageIndex, box.bbox, box.text)
        draftText = box.text
    }

    private fun startNewText(model: PageModel, bbox: Rect) {
        draft = TextDraft(null, model.pageIndex, bbox, "")
        draftText = ""
        if (sheet == Sheet.FONTS) sheet = Sheet.NONE
    }

    /** Done: the typed text becomes a replaceText, or an addTextBox for new text. */
    fun applyDraft(v: ViewerState? = null) {
        val d = draft ?: return
        draft = null
        val text = draftText
        if (d.boxId != null) {
            if (text != d.original) app.edit(Json.obj("type" to Json.Str("replaceText"), "elementId" to Json.Str(d.boxId), "text" to Json.Str(text)))
            return
        }
        if (text.isBlank()) return
        val model = page(d.pageIndex) ?: return
        val id = newId()
        app.edit(addTextOp(model, id, d.bbox, text, fontSize, fontFamily, v?.let { ring(it, d.pageIndex) }))
        tool = Tool.SELECT
        selected = id
    }

    /** Back: the typed text is dropped. */
    fun cancelDraft() {
        draft = null
    }

    fun delete(id: String? = selected) {
        id ?: return
        menu = null
        selected = null
        if (sheet == Sheet.INSPECTOR) sheet = Sheet.NONE
        app.edit(Json.obj("type" to Json.Str("deleteElement"), "elementId" to Json.Str(id)))
    }

    fun duplicate(v: ViewerState, id: String? = selected) {
        val (model, box) = boxOf(id) ?: return
        menu = null
        val copy = newId()
        app.edit(duplicateOp(model, box, copy, ring(v, model.pageIndex)))
        selected = copy
    }

    fun openInspector(id: String? = selected) {
        menu = null
        selected = id
        sheet = Sheet.INSPECTOR
    }

    /** Inspector X/Y/W: X is the left edge, Y the top edge, in points from the page's bottom-left corner. */
    fun moveTo(v: ViewerState, x: Double?, y: Double?, width: Double?) {
        val (model, box) = boxOf(selected) ?: return
        if (width != null && abs(width - (box.bbox.x1 - box.bbox.x0)) > 1e-6) {
            app.edit(Json.obj("type" to Json.Str("moveElement"), "elementId" to Json.Str(box.id), "dx" to Json.Num(0.0), "dy" to Json.Num(0.0), "width" to Json.Num(width)))
            return
        }
        val dx = x?.let { it - box.bbox.x0 } ?: 0.0
        val dy = y?.let { it - box.bbox.y1 } ?: 0.0
        if (abs(dx) > 1e-6 || abs(dy) > 1e-6) app.edit(moveOp(model, app.history.ops, box.id, dx, dy, ring(v, model.pageIndex)))
    }

    /** setTextStyle with only what was changed. */
    fun style(color: Color? = null, align: String? = null, lineSpacing: Double? = null) {
        val id = selected ?: return
        app.edit(
            Json.obj(
                "type" to Json.Str("setTextStyle"), "elementId" to Json.Str(id), "color" to color?.toJson(),
                "align" to align?.let { Json.Str(it) }, "lineSpacing" to lineSpacing?.let { Json.Num(it) },
            ),
        )
    }

    fun showMatch(v: ViewerState, i: Int) {
        val m = matches
        if (m.isEmpty()) return
        matchIndex = ((i % m.size) + m.size) % m.size
        val match = m[matchIndex]
        val cell = match.cell
        if (cell != null) {
            tables.selectCell(cell)
            com.pagepatch.core.edit.cellOf(app.pages.orEmpty(), cell)?.let { (t, c) -> v.reveal(t.pageIndex, c.bbox) }
            return
        }
        select(match.boxId)
        boxOf(match.boxId)?.let { (p, b) -> v.reveal(p.pageIndex, b.bbox) }
    }

    fun replaceCurrent() {
        val m = matches.getOrNull(matchIndex) ?: return
        if (m.editable) app.edit(replaceOp(m, query, replacement)) else message = Res.string.edit_undecodable
    }

    fun replaceAll() {
        val ops = matches.filter { it.editable }.map { replaceOp(it, query, replacement) }
        if (ops.isNotEmpty()) app.edit(ops)
    }

    fun goToChange(v: ViewerState, id: String, pageIndex: Int?) {
        val box = boxOf(id)
        if (box != null) {
            selected = id
            v.reveal(box.first.pageIndex, box.second.bbox)
        } else if (pageIndex != null) {
            v.goToPage(pageIndex)
        }
    }

    /** Esc, or Back with nothing else open: the selection goes, then the tool returns to Select. */
    fun escape(): Boolean {
        when {
            draft != null -> cancelDraft()
            field != null -> closeField()
            tables.escape() -> {}
            menu != null -> menu = null
            sheet != Sheet.NONE -> sheet = Sheet.NONE
            signing.selected != null -> signing.select(null)
            selected != null -> select(null)
            tool != Tool.SELECT -> chooseTool(Tool.SELECT)
            else -> return false
        }
        return true
    }

    private fun newId(): String = "n-" + System.currentTimeMillis().toString(36) + (added++).toString(36)

    /** The page's rendered pixels around a rectangle, for the fill under moved or new text; none at night. */
    private fun ring(v: ViewerState, pageIndex: Int): ((Rect) -> Color?)? {
        val b = v.bitmaps[pageIndex]?.takeIf { !it.night && !it.stale } ?: return null
        val g = v.document.geometry[pageIndex]
        val m = pageToPixels(g.view, g.rotate.toDouble(), b.scale)
        val bmp = b.bitmap.asAndroidBitmap()
        return { r -> ringColor(bmp.width, bmp.height, { x, y -> bmp.getPixel(x, y) }, b.scale, { x, y -> apply(m, x, y) }, r) }
    }
}
