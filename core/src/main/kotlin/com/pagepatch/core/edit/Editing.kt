package com.pagepatch.core.edit

import com.pagepatch.core.Color
import com.pagepatch.core.Rect
import com.pagepatch.core.jsHypot
import com.pagepatch.core.json.Json
import com.pagepatch.core.model.PageModel
import com.pagepatch.core.model.TextBox
import com.pagepatch.core.model.toJson
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * The editor's side of the op list, ported from the web editor (store.ts, background.ts, snap.tsx, Find.tsx,
 * Changes.tsx): undo and redo, hit testing, snapping, the ops that a drag, a tap or a replace makes, and the
 * text of the Changes list. Coordinates are PDF user space (y up); tolerances are given in points by the caller.
 */

/** The op list with its redo stack. Undo drops the last op; revert all drops every op and one redo brings them back. */
class History(val ops: List<Json> = emptyList(), val redo: List<List<Json>> = emptyList()) {
    val canUndo get() = ops.isNotEmpty()
    val canRedo get() = redo.isNotEmpty()

    fun append(more: List<Json>) = History(ops + more, emptyList())
    /**
     * Drops the last op. Measured scan layouts stay (they describe the original): the change before them goes, and
     * so do the layouts of a page whose straightening it was.
     */
    fun undo(): History {
        val i = ops.indexOfLast { type(it) != "scanLayout" }
        if (i < 0) return this
        val undone = ops[i]
        return History(withoutStaleLayouts(ops.filterIndexed { k, _ -> k != i }, deskewedPages(listOf(undone))), redo + listOf(listOf(undone)))
    }

    /** Appends deskewPage ops (the last one per page wins); the layouts measured on those pages before go. */
    fun deskew(list: List<Json>) = History(withoutStaleLayouts(ops, deskewedPages(list)) + list, emptyList())

    /** Takes back the last `count` ops, a change the user cancelled (a new page they didn't want). */
    fun revert(count: Int) = History(ops.dropLast(count), redo)
    fun redo(): History = if (redo.isEmpty()) this else History(ops + redo.last(), redo.dropLast(1))
    fun revertAll(): History = if (ops.isEmpty()) this else History(emptyList(), redo + listOf(ops))
    /** Takes back one change anywhere in the list; not redoable. */
    fun remove(index: Int) = History(ops.filterIndexed { k, _ -> k != index }, emptyList())
}

private fun type(op: Json) = (op.obj["type"] as? Json.Str)?.value
private fun pageOf(op: Json) = (op.obj["pageIndex"] as? Json.Num)?.value?.toInt()
private fun deskewedPages(ops: List<Json>) = ops.filter { type(it) == "deskewPage" }.mapNotNull(::pageOf)

/** A page's scanLayout is measured on the straightened page, so it goes when the page's deskew changes. */
private fun withoutStaleLayouts(ops: List<Json>, pages: List<Int>) = ops.filter { type(it) != "scanLayout" || pageOf(it) !in pages }

/** Id of the box or table an op changes. */
fun opTarget(op: Json): String {
    val o = op.obj
    if (o.getValue("type").str == "addTextBox") return o.getValue("id").str
    if (o.getValue("type").str == "fillField") return "field:" + o.getValue("name").str
    if (o.getValue("type").str in setOf("placeSignature", "removeSignature")) return "signature:" + o.getValue("id").str
    return ((o["tableId"] ?: o["elementId"]) as? Json.Str)?.value ?: o.getValue("type").str
}

/** Page where an op's element is shown now, else the op's own page, else the original models (deleted elements). */
fun opPage(op: Json, pages: List<PageModel>, origPages: List<PageModel>): Int? {
    val id = opTarget(op)
    fun on(list: List<PageModel>) = list.firstOrNull { pg -> pg.textBoxes.any { it.id == id } || pg.tables.any { it.id == id } }?.pageIndex
    return on(pages) ?: (op.obj["pageIndex"] as? Json.Num)?.value?.toInt() ?: on(origPages)
}

private fun clip(s: String, n: Int = 28): String {
    val one = s.replace(Regex("\\s+"), " ").trim()
    return if (one.length > n) one.take(n - 1) + "…" else one
}

private fun fixed1(v: Double): String = String.format(java.util.Locale.ROOT, "%.1f", v)

/** The Changes list entry for an op; `name` names its element ("box", "table"). Page flow and page ops come with M7. */
/** The Changes list's text for `op`; `before` are the ops ahead of it and `pageCount` the pages before any arrangement. */
fun describeOp(op: Json, name: String, before: List<Json> = emptyList(), pageCount: Int = 0): String {
    val o = op.obj
    fun str(k: String) = (o[k] as? Json.Str)?.value
    fun num(k: String) = (o[k] as? Json.Num)?.value
    return when (str("type")) {
        "replaceText" -> "Edit text → “${clip(str("text")!!)}”"
        "fillField" -> when (val v = o.getValue("value")) {
            is Json.Bool -> "${if (v.value) "Tick" else "Untick"} “${str("name")}”"
            is Json.Arr -> "Fill “${str("name")}” → ${v.items.joinToString(", ") { "“${clip(it.str, 12)}”" }}"
            else -> "Fill “${str("name")}” → “${clip(v.str, 20)}”"
        }
        "addTextBox" -> "Add text “${clip(str("text")!!)}”"
        "placeSignature" -> when {
            before.any { it.obj["type"] == o["type"] && it.obj["id"] == o["id"] } -> if (str("field") != null) "Sign “${str("field")}” again" else "Move signature"
            str("field") != null -> "Sign “${str("field")}”"
            else -> "Add signature on page ${num("pageIndex")!!.toInt() + 1}"
        }
        "removeSignature" -> "Delete signature"
        "flattenForm" -> "Flatten the form"
        "deleteElement" -> "Delete $name"
        "moveElement" -> if (num("width") != null) "Resize $name"
        else "Move $name (${fixed1(num("dx")!!)}, ${fixed1(num("dy")!!)} pt)" + if (o["background"].let { it != null && it != Json.Null }) ", fill" else ""
        "setTextStyle" -> {
            val bg = o["background"]
            val parts = listOfNotNull(
                if (o["color"] != null) "colour" else null,
                str("align"),
                num("lineSpacing")?.let { "spacing ${Json.Num(it).stringify()}" },
                bg?.let { if (it == Json.Null) "no fill" else "fill" },
            )
            if (parts.isEmpty()) "Style $name" else "Style $name: ${parts.joinToString(", ")}"
        }
        "tableInsertRow" -> "Insert row ${str("position")} ${num("index")!!.toInt() + 1}"
        "tableDeleteRow" -> "Delete row ${num("index")!!.toInt() + 1}"
        "tableInsertCol" -> "Insert column ${str("position")} of ${num("index")!!.toInt() + 1}"
        "tableDeleteCol" -> "Delete column ${num("index")!!.toInt() + 1}"
        "setCellText" -> {
            val cell = "R${num("row")!!.toInt() + 1}C${num("col")!!.toInt() + 1}"
            val text = str("text").orEmpty()
            if (text.isNotEmpty()) "Cell $cell → “${clip(text, 20)}”" else "Clear cell $cell"
        }
        "defineTable" -> {
            val v = (o.getValue("vertices") as Json.Arr).items
            val spans = (o["spans"] as? Json.Arr)?.items?.size ?: 0
            "Table setup ${v.size - 1}×${(v[0] as Json.Arr).items.size - 1}" + if (spans > 0) ", $spans merged" else ""
        }
        "resizeTable" -> {
            val c = o["colWidths"] != null
            val r = o["rowHeights"] != null
            "Resize table ${if (c) "columns" else ""}${if (c && r) " and " else ""}${if (r) "rows" else ""}"
        }
        "setPageFlow" -> if (str("newPages") == "copy") "New pages copy the header/footer" + (if (str("pageNumbers") == "omit") " (no page number)" else "") else "New pages are empty"
        "tableContinuation" -> if ((o["repeatHeader"] as? Json.Bool)?.value == true) "Continued table repeats its header rows" else "Continued table without header rows"
        "scanLayout" -> "Scan layout of page ${num("pageIndex")!!.toInt() + 1} (${(o["lines"] as? Json.Arr)?.items?.size ?: 0} lines)"
        "deskewPage" -> "Straighten page by ${String.format(java.util.Locale.ROOT, "%.2f", num("angle")!!)}°"
        "arrangePages" -> describeArrange(op, before.lastOrNull { type(it) == "arrangePages" }, pageCount)
        else -> str("type")!!
    }
}

private class Entry(val page: Int, val rotate: Int)

private fun entriesOf(op: Json): List<Entry> = op.obj.getValue("order").arr.map { e -> Entry(e.obj.getValue("page").num.toInt(), (e.obj["rotate"] as? Json.Num)?.value?.toInt() ?: 0) }
private fun blanksOf(op: Json?): List<Json> = (op?.obj?.get("blanks") as? Json.Arr)?.items ?: emptyList()

/** Names a page-list change by comparing it with the arrangement before it; page numbers are display positions. */
private fun describeArrange(op: Json, prev: Json?, pageCount: Int): String {
    val before = prev?.let(::entriesOf) ?: List(pageCount) { Entry(it, 0) }
    val order = entriesOf(op)
    val blanks = blanksOf(op)
    val added = blanks.size - blanksOf(prev).size
    fun at(list: List<Entry>, page: Int) = list.indexOfFirst { it.page == page } + 1
    fun pages(list: List<Entry>) = list.map { it.page }
    val all = "Arrange pages (${order.size} pages)"
    if (added == 1 && order.size == before.size + 1) {
        val copy = blanks.last().obj["copy"]
        if (copy != null) return "Duplicate page ${at(order, copy.num.toInt())}"
        val k = at(order, pageCount + blanks.size - 1)
        return if (k == 1) "Insert a blank page first" else "Insert a blank page after page ${k - 1}"
    }
    if (added != 0) return all
    if (order.size == before.size - 1) {
        val gone = before.firstOrNull { at(order, it.page) == 0 }
        if (gone != null && pages(before).filter { it != gone.page } == pages(order)) return "Delete page ${at(before, gone.page)}"
    }
    if (order.size == before.size) {
        if (pages(before) == pages(order)) {
            val turned = order.filterIndexed { i, e -> e.rotate != before[i].rotate }
            if (turned.size == 1) return "Rotate page ${at(order, turned[0].page)} to ${turned[0].rotate}°"
        } else {
            val moved = before.firstOrNull { e -> pages(before).filter { it != e.page } == pages(order).filter { it != e.page } }
            if (moved != null) return "Move page ${at(before, moved.page)} to position ${at(order, moved.page)}"
        }
    }
    return all
}

/**
 * The editor's page list, ported from the web's PageList: each change is one arrangePages op over the pages in
 * display order. Pages added by the flow come after the arranged ones and have no tools. `pages` are the edited
 * models, `ops` the op list; each function gives the op to append, or null when nothing changes.
 */
class PageArrange(private val ops: List<Json>, private val pages: List<PageModel>) {
    private val arrange = ops.lastOrNull { type(it) == "arrangePages" }
    /** Pages before the flow added any: the original pages, blanks and copies. */
    val base: Int = pages.count { it.added != true }
    /** Edit page indices in display order (added pages last). */
    val order: List<Int> = displayOrder(arrange?.let { EditOp.parse(it) as EditOp.ArrangePages }, pages.size, base)
    private val rotation = arrange?.let(::entriesOf)?.associate { it.page to it.rotate } ?: emptyMap()
    private val entries: List<Entry> get() = order.filter { it < base }.map { Entry(it, rotation[it] ?: 0) }

    fun rotation(k: Int): Int = rotation[k] ?: 0

    private fun op(list: List<Entry>, blanks: List<Json> = blanksOf(arrange)): Json = Json.obj(
        "type" to Json.Str("arrangePages"),
        "order" to Json.Arr(list.map { e -> Json.obj("page" to Json.Num(e.page.toDouble()), "rotate" to e.rotate.takeIf { it != 0 }?.let { Json.Num(it.toDouble()) }) }),
        "blanks" to Json.Arr(blanks),
    )

    fun rotate(k: Int, by: Int = 90): Json = op(entries.map { if (it.page == k) Entry(it.page, (((it.rotate + by) % 360) + 360) % 360) else it })

    fun remove(k: Int): Json? = if (entries.size <= 1) null else op(entries.filter { it.page != k })

    /** A blank page after `k`, the size `k` is shown at. */
    fun insertBlank(k: Int): Json {
        val m = pages[k]
        val w = m.view.x1 - m.view.x0
        val h = m.view.y1 - m.view.y0
        val turned = ((m.rotate.toInt() + rotation(k)) % 180) != 0
        val list = entries.toMutableList()
        list.add(list.indexOfFirst { it.page == k } + 1, Entry(base, 0))
        val size = if (turned) h to w else w to h
        return op(list, blanksOf(arrange) + Json.obj("width" to Json.Num(size.first), "height" to Json.Num(size.second)))
    }

    /** A copy of `k` after it; a straightened page's copy is straightened the same. */
    fun duplicate(k: Int): List<Json> {
        val list = entries.toMutableList()
        list.add(list.indexOfFirst { it.page == k } + 1, Entry(base, rotation(k)))
        val arranged = op(list, blanksOf(arrange) + Json.obj("copy" to Json.Num(k.toDouble())))
        val tilt = ops.lastOrNull { type(it) == "deskewPage" && pageOf(it) == k }
        return if (tilt == null) listOf(arranged) else listOf(arranged, Json.Obj(LinkedHashMap(tilt.obj).also { it["pageIndex"] = Json.Num(base.toDouble()) }))
    }

    /** `k` dragged to a place in the arranged pages, from 0; the pages between shift by one. */
    fun moveTo(k: Int, position: Int): Json? {
        val list = entries.toMutableList()
        val i = list.indexOfFirst { it.page == k }
        if (i < 0 || position !in list.indices || position == i) return null
        list.add(position, list.removeAt(i))
        return op(list)
    }

    /** `k` one place earlier (`step` -1) or later (+1). */
    fun moveBy(k: Int, step: Int): Json? {
        val list = entries.toMutableList()
        val i = list.indexOfFirst { it.page == k }
        val j = i + step
        if (i < 0 || j !in list.indices) return null
        list[i] = list[j].also { list[j] = list[i] }
        return op(list)
    }
}

/** The bytes a save writes: the edited file with the last arrangement applied in place (order, rotation, deletion). */
fun savedBytes(edited: ByteArray, ops: List<Json>, pages: List<PageModel>): ByteArray {
    if (ops.none { type(it) == "arrangePages" }) return edited
    val list = PageArrange(ops, pages)
    return com.pagepatch.core.arrangePdf(edited, list.order.map { it to list.rotation(it).takeIf { r -> r != 0 } })
}

/** The box under (x, y), else the nearest one within `slop` points; the smallest box wins where boxes overlap. */
fun boxAt(model: PageModel, x: Double, y: Double, slop: Double): TextBox? {
    fun distance(r: Rect) = jsHypot(max(0.0, max(r.x0 - x, x - r.x1)), max(0.0, max(r.y0 - y, y - r.y1)))
    val inside = model.textBoxes.filter { distance(it.bbox) == 0.0 }
    if (inside.isNotEmpty()) return inside.minBy { (it.bbox.x1 - it.bbox.x0) * (it.bbox.y1 - it.bbox.y0) }
    return model.textBoxes.filter { distance(it.bbox) <= slop }.minByOrNull { distance(it.bbox) }
}

class Snap(val dx: Double, val dy: Double, val guideX: Double?, val guideY: Double?)

/** Edges and centres of the page and of every box and table except `exclude`. */
class SnapTargets(val xs: List<Double>, val ys: List<Double>)

fun snapTargets(model: PageModel, exclude: String?): SnapTargets {
    val v = model.view
    val xs = mutableListOf(v.x0, (v.x0 + v.x1) / 2, v.x1)
    val ys = mutableListOf(v.y0, (v.y0 + v.y1) / 2, v.y1)
    for (r in model.textBoxes.filter { it.id != exclude }.map { it.bbox } + model.tables.filter { it.id != exclude }.map { it.bbox }) {
        xs += listOf(r.x0, (r.x0 + r.x1) / 2, r.x1)
        ys += listOf(r.y0, (r.y0 + r.y1) / 2, r.y1)
    }
    return SnapTargets(xs, ys)
}

private fun nearest(edges: List<Double>, targets: List<Double>, tol: Double): Pair<Double, Double>? {
    var best: Pair<Double, Double>? = null
    for (e in edges) for (t in targets) if (abs(t - e) <= tol && (best == null || abs(t - e) < abs(best.first))) best = (t - e) to t
    return best
}

/** Correction that snaps the left/centre/right and bottom/middle/top of `r` to the closest target within `tol`. */
fun snapRect(r: Rect, targets: SnapTargets, tol: Double): Snap {
    val x = nearest(listOf(r.x0, (r.x0 + r.x1) / 2, r.x1), targets.xs, tol)
    val y = nearest(listOf(r.y0, (r.y0 + r.y1) / 2, r.y1), targets.ys, tol)
    return Snap(x?.first ?: 0.0, y?.first ?: 0.0, x?.second, y?.second)
}

/**
 * Rounds a length made by a finger or a pointer to 0.1 pt. A touch can't place anything finer than about 0.3 pt
 * at the zoom an editor is used at, and round numbers keep the op list and the Changes list readable.
 */
fun touchPt(v: Double): Double = (v * 10).roundToLong() / 10.0

fun isWhite(c: Color): Boolean {
    val v = c.values
    return when (c.space) {
        "gray" -> v[0] >= 0.96
        "rgb" -> v.all { it >= 0.96 }
        "cmyk" -> v.all { it <= 0.04 }
        else -> false
    }
}

/** Fill under `id` after `ops`: a colour, or null when there is none. */
fun fillOf(ops: List<EditOp>, id: String): Color? {
    var fill: Color? = null
    for (o in ops) {
        val bg = when {
            o is EditOp.AddTextBox && o.id == id -> o.background.let { if (it is EditOp.Background.Unset) EditOp.Background.None else it }
            o is EditOp.MoveElement && o.elementId == id -> o.background
            o is EditOp.SetTextStyle && o.elementId == id -> o.background
            else -> EditOp.Background.Unset
        }
        when (bg) {
            EditOp.Background.Unset -> {}
            EditOp.Background.None -> fill = null
            is EditOp.Background.Fill -> fill = bg.color
        }
    }
    return fill
}

/**
 * The page's pixels around a rectangle: the most frequent colour (4 bits per channel) on a ring 2.5 pt outside
 * `rect` (outside a fill painted there) and 2 px more. `toPx` maps user space to pixel coordinates, `pxPerPt` is
 * the render scale; `pixel` reads one ARGB pixel, so a caller need not copy a whole page bitmap.
 */
fun ringColor(width: Int, height: Int, pixel: (Int, Int) -> Int, pxPerPt: Double, toPx: (Double, Double) -> DoubleArray, rect: Rect): Color? {
    val a = toPx(rect.x0 - 2.5, rect.y0 - 2.5)
    val b = toPx(rect.x1 + 2.5, rect.y1 + 2.5)
    val pad = 2 * pxPerPt
    val l = min(a[0], b[0]) - pad
    val r = max(a[0], b[0]) + pad
    val t = min(a[1], b[1]) - pad
    val bt = max(a[1], b[1]) + pad
    val step = 2 * pxPerPt
    val pts = mutableListOf<Pair<Double, Double>>()
    var x = l
    while (x <= r) { pts += x to t; pts += x to bt; x += step }
    var y = t
    while (y <= bt) { pts += l to y; pts += r to y; y += step }
    class Bin(var n: Int = 0, var r: Long = 0, var g: Long = 0, var b: Long = 0)
    val bins = LinkedHashMap<Int, Bin>()
    for ((px0, py0) in pts) {
        val px = Math.round(px0).toInt()
        val py = Math.round(py0).toInt()
        if (px < 0 || py < 0 || px >= width || py >= height) continue
        val c = pixel(px, py)
        val rr = (c shr 16) and 255
        val gg = (c shr 8) and 255
        val bb = c and 255
        val bin = bins.getOrPut(((rr shr 4) shl 8) or ((gg shr 4) shl 4) or (bb shr 4)) { Bin() }
        bin.n++; bin.r += rr; bin.g += gg; bin.b += bb
    }
    val best = bins.values.maxByOrNull { it.n } ?: return null
    return Color("rgb", listOf(best.r, best.g, best.b).map { Math.round(it.toDouble() / best.n) / 255.0 })
}

/** Background at `rect`: the topmost filled shape under its centre, else the page's pixels around it (`ring`). */
fun detectBackground(model: PageModel, rect: Rect, ring: ((Rect) -> Color?)?): Color? {
    val cx = (rect.x0 + rect.x1) / 2
    val cy = (rect.y0 + rect.y1) / 2
    val top = model.backgrounds.lastOrNull { cx >= it.bbox.x0 && cx <= it.bbox.x1 && cy >= it.bbox.y0 && cy <= it.bbox.y1 }
    top?.color?.let { return it }
    return ring?.invoke(rect)
}

/** Fill for text placed at `rect`: the detected colour over a non-white area; Json.Null drops a stale fill; null leaves it. */
fun fillAt(model: PageModel, rect: Rect, current: Color?, ring: ((Rect) -> Color?)?): Json? {
    val d = detectBackground(model, rect, ring)
    if (d != null && !isWhite(d)) return d.toJson()
    return if (current != null) Json.Null else null
}

/** moveElement for a box or table; a text box gets the fill detected at its destination. */
fun moveOp(model: PageModel, ops: List<Json>, id: String, dx: Double, dy: Double, ring: ((Rect) -> Color?)?): Json {
    val box = model.textBoxes.firstOrNull { it.id == id }
    val dest = box?.bbox?.let { Rect(it.x0 + dx, it.y0 + dy, it.x1 + dx, it.y1 + dy) }
    val background = dest?.let { fillAt(model, it, fillOf(ops.map { o -> EditOp.parse(o) }, id), ring) }
    return Json.obj("type" to Json.Str("moveElement"), "elementId" to Json.Str(id), "dx" to Json.Num(dx), "dy" to Json.Num(dy), "background" to background)
}

/** The box a tap at (x, y) adds: its top-left corner there, 200 pt wide (up to the page edge), 1.4 lines high. */
fun tappedBox(model: PageModel, x: Double, y: Double, fontSize: Double) = Rect(x, y - fontSize * 1.4, min(x + 200, model.view.x1), y)

fun addTextOp(model: PageModel, id: String, bbox: Rect, text: String, fontSize: Double, fontFamily: String?, ring: ((Rect) -> Color?)?): Json =
    Json.obj(
        "type" to Json.Str("addTextBox"), "id" to Json.Str(id), "pageIndex" to Json.Num(model.pageIndex.toDouble()), "bbox" to bbox.toJson(),
        "text" to Json.Str(text), "fontSize" to Json.Num(fontSize), "fontFamily" to fontFamily?.let { Json.Str(it) },
        "background" to fillAt(model, bbox, null, ring)?.takeIf { it != Json.Null },
    )

/** A copy of a box as new text just below it, in the box's first font and size. */
fun duplicateOp(model: PageModel, box: TextBox, id: String, ring: ((Rect) -> Color?)?): Json {
    val run = box.runs.first()
    val size = touchPt(run.fontSize * jsHypot(run.matrix[2], run.matrix[3]))
    val h = box.bbox.y1 - box.bbox.y0
    val shift = min(h + size * 0.6, box.bbox.y0 - model.view.y0).coerceAtLeast(0.0)
    val bbox = Rect(box.bbox.x0, box.bbox.y0 - shift, box.bbox.x1, box.bbox.y1 - shift)
    return addTextOp(model, id, bbox, box.text, size, run.fontName, ring)
}

/** A text box (`boxId`) or a table cell (`cell`) containing the query. */
class Match(val page: Int, val boxId: String?, val text: String, val editable: Boolean, val cell: CellPick? = null)

/** Text boxes and table cells containing `query` (case ignored), page by page, then top to bottom and left to right. */
fun findMatches(pages: List<PageModel>, query: String): List<Match> {
    if (query.isEmpty()) return emptyList()
    return pages.flatMap { pg ->
        val found = ArrayList<Pair<Match, Rect>>()
        for (b in pg.textBoxes) if (b.text.contains(query, ignoreCase = true)) found.add(Match(pg.pageIndex, b.id, b.text, b.runs.all { it.decodable }) to b.bbox)
        for (t in pg.tables) for (c in t.cells) {
            if (c.covered != true && c.text.contains(query, ignoreCase = true)) found.add(Match(pg.pageIndex, null, c.text, true, CellPick(t.id, c.row, c.col)) to c.bbox)
        }
        found.sortedWith(compareByDescending<Pair<Match, Rect>> { it.second.y1 }.thenBy { it.second.x0 }).map { it.first }
    }
}

/** The edit that replaces every occurrence of `query` in a match. */
fun replaceOp(m: Match, query: String, by: String): Json {
    val text = Regex(Regex.escape(query), RegexOption.IGNORE_CASE).replace(m.text) { by }
    val c = m.cell ?: return Json.obj("type" to Json.Str("replaceText"), "elementId" to Json.Str(m.boxId!!), "text" to Json.Str(text))
    return Json.obj("type" to Json.Str("setCellText"), "tableId" to Json.Str(c.tableId), "row" to Json.Num(c.row.toDouble()), "col" to Json.Num(c.col.toDouble()), "text" to Json.Str(text))
}

class FontChoice(val name: String, val fontSize: Double?, val sample: com.pagepatch.core.model.TextRun?)

/** Fonts the PDF uses (their first readable run, for a sample cut from the page), then Helvetica, Times and Courier if it doesn't. */
fun documentFonts(pages: List<PageModel>): List<FontChoice> {
    val seen = LinkedHashMap<String, com.pagepatch.core.model.TextRun>()
    for (p in pages) for (b in p.textBoxes) for (r in b.runs) if (r.decodable && r.text.trim().length > 1 && r.fontName !in seen) seen[r.fontName] = r
    return seen.map { (name, run) -> FontChoice(name, touchPt(run.fontSize * jsHypot(run.matrix[2], run.matrix[3])), run) } +
        listOf("Helvetica", "Times-Roman", "Courier").filter { it !in seen }.map { FontChoice(it, null, null) }
}

/** Pixels per point of the renders the page flow's scan layouts and Straighten measure, as on the web. */
const val LAYOUT_PX_PER_PT = 2.0
const val TILT_PX_PER_PT = 1.5

/** A scanned page's measured layout (its ink lines and paper) as a scanLayout op, or null when it has no ink. */
fun scanLayoutOp(pageIndex: Int, region: com.pagepatch.core.pixels.Region, pxPerPt: Double): Json? {
    val l = com.pagepatch.core.pixels.scanLayout(region, pxPerPt) ?: return null
    return Json.obj(
        "type" to Json.Str("scanLayout"), "pageIndex" to Json.Num(pageIndex.toDouble()),
        "lines" to Json.Arr(l.lines.take(2000).map { Json.obj("y0" to Json.Num(it.y0), "y1" to Json.Num(it.y1)) }),
        "paper" to l.paper.toJson(),
    )
}

/**
 * The deskewPage op that straightens a scanned page, measured on its render: the detected angle (or `angle`, clamped
 * to ±15° and rounded to 0.01°) over the page's paper colour (`paper` when the page was straightened before). Null when
 * no ink is found.
 */
fun deskewOp(pageIndex: Int, region: com.pagepatch.core.pixels.Region, pxPerPt: Double, angle: Double? = null, paper: Json? = null): Json? {
    val detected = com.pagepatch.core.pixels.detectSkew(region.img) ?: return null
    val measuredPaper = com.pagepatch.core.pixels.scanLayout(region, pxPerPt)?.paper ?: return null
    val a = angle?.let { Math.round(it.coerceIn(-15.0, 15.0) * 100) / 100.0 } ?: detected
    return Json.obj("type" to Json.Str("deskewPage"), "pageIndex" to Json.Num(pageIndex.toDouble()), "angle" to Json.Num(a), "paper" to (paper ?: measuredPaper.toJson()))
}

/** A scanned page: one the analysis can't edit, and not one the flow added. */
fun isScan(m: PageModel) = !m.editable && m.added != true

/** The last deskewPage op of page `k`. */
fun deskewOf(ops: List<Json>, k: Int): Json? = ops.lastOrNull { type(it) == "deskewPage" && pageOf(it) == k }

private val PAGE_LEVEL = setOf("deskewPage", "scanLayout", "setPageFlow", "tableContinuation", "arrangePages")

/** Whether page `k` has edits other than its straightening; those are in its current coordinates, so straightening waits for them to go. */
fun hasPageEdits(ops: List<Json>, pages: List<PageModel>, origPages: List<PageModel>, k: Int): Boolean =
    ops.any { type(it) !in PAGE_LEVEL && opPage(it, pages, origPages) == k }
