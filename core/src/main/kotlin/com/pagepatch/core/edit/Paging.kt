package com.pagepatch.core.edit

import com.pagepatch.core.Color
import com.pagepatch.core.Matrix
import com.pagepatch.core.Rect
import com.pagepatch.core.apply
import com.pagepatch.core.content.Operand
import com.pagepatch.core.content.ParsedContent
import com.pagepatch.core.content.StreamPatch
import com.pagepatch.core.content.applyPatch
import com.pagepatch.core.model.Cell
import com.pagepatch.core.model.FlowFrom
import com.pagepatch.core.model.FontCache
import com.pagepatch.core.model.ImageItem
import com.pagepatch.core.model.InkBox
import com.pagepatch.core.model.MeshVertex
import com.pagepatch.core.model.PageModel
import com.pagepatch.core.model.RasterLook
import com.pagepatch.core.model.Row
import com.pagepatch.core.model.RunInternal
import com.pagepatch.core.model.Table
import com.pagepatch.core.model.TableSetup
import com.pagepatch.core.model.TextBox
import com.pagepatch.core.model.TextRun
import com.pagepatch.core.model.headerRowsOf
import com.pagepatch.core.model.interpretPage
import com.pagepatch.core.model.pageContentBytes
import com.pagepatch.core.model.roleStrokes
import com.pagepatch.core.mul
import com.pagepatch.core.pdf.JsNumber
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.rectFromPoints
import java.math.BigDecimal
import java.math.RoundingMode

/** Port of edit/paging.ts: content pushed past a page's body bottom continues on the next page. */

data class Span(val y0: Double, val y1: Double)

/** Text of a box that reads like a page number, with its horizontal extent. */
data class PageNumberText(val text: String, val x0: Double, val x1: Double)

/**
 * A painted element of a page: `y0`/`y1` where the edited page draws it, `orig` where it was before
 * the reflow under tables (null: new content). `pushed`: moved by a table's growth (or a table row
 * that did), the only content that may leave its page. `tableId`/`row`: a table row (or merged cell).
 */
data class FlowUnit(
    val y0: Double,
    val y1: Double,
    val orig: Span? = null,
    val table: Boolean = false,
    val pushed: Boolean = false,
    val tableId: String? = null,
    val row: Int? = null,
    val pageNumber: PageNumberText? = null,
)

/** A table's top (bottom) edge line at `y`, painted within `ext` of it, across `x0..x1`. */
data class TableEdge(val y: Double, val ext: Double, val x0: Double, val x1: Double)

class FlowPage(
    val view: Rect,
    val units: List<FlowUnit>,
    /** Header-row bands of the page's tables (those with header rows and body rows under them). */
    val headers: Map<String, Span> = emptyMap(),
    val tops: Map<String, TableEdge> = emptyMap(),
    val bottoms: Map<String, TableEdge> = emptyMap(),
    /** Scanned page with a measured layout: uncovered areas get the paper colour. */
    val paper: Color? = null,
)

class EdgeExtent(val tableId: String, val x0: Double, val x1: Double)

/**
 * The edited page `src`, clipped to its band `y0..y1` and translated by `dy`. `repeat`: the header rows
 * of that table, repeated over its continued part. `omit`: areas whose text is left out (page numbers).
 * `edge`: that table's top (bottom) edge, drawn over the top of a continued part without a header.
 */
class FlowDraw(var y0: Double, var y1: Double, val src: Int, val dy: Double, val repeat: String? = null, val omit: List<Rect>? = null, val edge: EdgeExtent? = null) {
    fun withSrc(s: Int) = FlowDraw(y0, y1, s, dy, repeat, omit, edge)
}

class PagePlan(val draws: List<FlowDraw>, val flowIn: List<Rect>, val paper: Color?)

class FlowOverflow(val pageIndex: Int, val by: Double, val pageNumber: String?)
data class FlowSplit(val tableId: String, val pageIndex: Int)

class FlowPlan(
    /** One per page, original pages first; null = the page stays as it is. */
    val pages: List<PagePlan?>,
    /** Original page whose header/footer bands the added pages copy (null for empty pages). */
    val template: Int?,
    val added: Int,
    /** Page the added pages follow and take their size from (null: the last page). */
    val last: Int?,
    val overflow: FlowOverflow?,
    val splits: List<FlowSplit>,
)

class FlowOptions(
    /** Tables whose header rows are repeated over every continued part. */
    val repeat: Set<String> = emptySet(),
    /** Page-number texts of the copied header/footer bands on added pages: keep or omit. */
    val pageNumbers: String? = null,
)

private const val HEADER_ZONE = 0.12
private const val BAND_GAP = 12.0
private const val MAX_MARGIN = 72.0
private const val MAX_GAP = 24.0
private const val EPS = 0.5

fun tableEdge(t: Table, top: Boolean): TableEdge? {
    val bw = t.setup?.borderWidth ?: 0.0
    val roles = if (top) listOf("outerTop", "bodyRow", "headerSeparator") else listOf("outerBottom", "bodyRow", "headerSeparator")
    val strokes = t.pattern?.let { p -> roles.flatMap { roleStrokes(p, it) } }
    val ext = if (t.setup?.origin == "raster") bw / 2 + Math.max(1.0, bw / 2)
    else if (strokes != null) (strokes.map { Math.abs(it.offset) + it.width / 2 } + 0.0).max() + 0.5
    else null
    if (ext == null || t.rows.isEmpty()) return null
    return TableEdge(if (top) t.rows[0].y1 else t.rows.last().y0, ext, t.bbox.x0 - ext, t.bbox.x1 + ext)
}

/** Overlapping spans merged, top first. */
private class Clustered(var y0: Double, val y1: Double, var table: Boolean, var pushed: Boolean, var tableId: String?, var row: Int?)

private fun clusters(spans: List<FlowUnit>): List<Clustered> {
    val out = ArrayList<Clustered>()
    for (s in spans.sortedByDescending { it.y1 }) {
        val last = out.lastOrNull()
        if (last != null && s.y1 > last.y0 + EPS) {
            last.y0 = Math.min(last.y0, s.y0)
            last.table = last.table || s.table
            last.pushed = last.pushed || s.pushed
            if (s.tableId != null && (last.tableId == null || s.row!! < last.row!!)) {
                last.tableId = s.tableId
                last.row = s.row
            }
        } else out.add(Clustered(s.y0, s.y1, s.table, s.pushed, s.tableId, if (s.tableId != null) s.row else null))
    }
    return out
}

private fun minOf0(values: List<Double>) = values.fold(Double.POSITIVE_INFINITY) { a, b -> Math.min(a, b) }
private fun maxOf0(values: List<Double>) = values.fold(Double.NEGATIVE_INFINITY) { a, b -> Math.max(a, b) }

/**
 * Header and footer bands from the original positions: the clusters above (below) the widest gap of
 * at least BAND_GAP that lies in the top (bottom) HEADER_ZONE of the page. Tables are never bands.
 */
fun pageBands(view: Rect, units: List<FlowUnit>): Pair<Span?, Span?> {
    val cs = clusters(units.mapNotNull { u -> u.orig?.let { FlowUnit(it.y0, it.y1, table = u.table) } })
    val zone = (view.y1 - view.y0) * HEADER_ZONE
    fun pick(list: List<Clustered>, inZone: (Clustered) -> Boolean, gapAfter: (Int) -> Double): Span? {
        var best = -1
        var bestGap = BAND_GAP
        var i = 0
        while (i < list.size - 1 && inZone(list[i]) && !list[i].table) {
            if (gapAfter(i) >= bestGap) {
                best = i
                bestGap = gapAfter(i)
            }
            i++
        }
        if (best < 0) return null
        val head = list.subList(0, best + 1)
        return Span(minOf0(head.map { it.y0 }), maxOf0(head.map { it.y1 }))
    }
    val header = pick(cs, { it.y0 >= view.y1 - zone }, { i -> cs[i].y0 - cs[i + 1].y1 })
    val up = cs.reversed()
    val footer = pick(up, { it.y1 <= view.y0 + zone }, { i -> up[i + 1].y0 - up[i].y1 })
    return header to footer
}

/**
 * `repeat`: a copy of a table's header rows over its continued part (not content of its own). `edge`: the first row
 * of a continued part without a header, which gets its table's top edge; `bottomEdge`: the last row before a cut.
 */
private data class Cluster(
    val y0: Double,
    val y1: Double,
    val tableId: String?,
    val row: Int?,
    val src: Int,
    val table: Boolean,
    val pushed: Boolean,
    val gapAbove: Double,
    val repeat: String? = null,
    val edge: TableEdge? = null,
    val bottomEdge: TableEdge? = null,
    val dy: Double = 0.0,
)

private class FixedUnit(val u: FlowUnit, val band: String)

private class PageInfo(
    val p: FlowPage,
    val header: Span?,
    val footer: Span?,
    val fixed: List<FixedUnit>,
    val own: List<Cluster>,
    val origTop: Double,
    val origBottom: Double,
)

/** JS `toFixed`: rounds the exact value half up, and keeps the sign of a negative value that rounds to 0. */
private fun jsFixedString(v: Double, digits: Int): String =
    (if (v < 0) "-" else "") + BigDecimal(Math.abs(v)).setScale(digits, RoundingMode.HALF_UP).toPlainString()

/** JS `Math.round`. */
private fun jsRound(v: Double) = Math.floor(v + 0.5)

/**
 * Lays the body content of every page out again: content pushed past a page's body bottom continues
 * at the top of the next page's body, whose own body moves down by as much and overflows in turn.
 * Past the last page, `newPages` decides whether pages are added. Cuts fall between clusters of
 * overlapping elements (table rows are separate clusters), so nothing is split. A table cut this way
 * repeats its header rows at the top of the continued part when `opts.repeat` has it.
 */
fun planFlow(pages: List<FlowPage>, newPages: String?, opts: FlowOptions = FlowOptions()): FlowPlan {
    val info = pages.mapIndexed { k, p ->
        val (header, footer) = pageBands(p.view, p.units)
        fun kind(u: FlowUnit) = when {
            u.orig != null && !u.table && header != null && u.orig.y0 >= header.y0 - EPS -> "header"
            u.orig != null && !u.table && footer != null && u.orig.y1 <= footer.y1 + EPS -> "footer"
            else -> "body"
        }
        val body = p.units.filter { kind(it) == "body" }
        val fixed = p.units.filter { kind(it) != "body" }.map { FixedUnit(it, kind(it)) }
        val cl = clusters(body)
        val own = cl.mapIndexed { i, c -> Cluster(c.y0, c.y1, c.tableId, c.row, k, c.table, c.pushed, if (i > 0) cl[i - 1].y0 - c.y1 else 0.0) }
        val origBody = body.mapNotNull { it.orig }
        PageInfo(p, header, footer, fixed, own, maxOf0(origBody.map { it.y1 }), minOf0(origBody.map { it.y0 }))
    }
    fun margin(f: (PageInfo) -> Double) = Math.max(0.0, Math.min(MAX_MARGIN, minOf0(info.map(f).filter { it.isFinite() })))
    val topMargin = Math.max(0.0, minOf0(info.map { it.p.view.y1 - it.origTop }.filter { it.isFinite() }))
    val bottomMargin = margin { it.origBottom - it.p.view.y0 }
    fun limits(i: PageInfo?, view: Rect, origBottom: Double? = i?.origBottom): Pair<Double, Double> {
        val top = if (i != null && i.origTop.isFinite()) i.origTop else if (i?.header != null) i.header.y0 - BAND_GAP else view.y1 - topMargin
        val bottom = Math.min(if (i?.footer != null) i.footer.y1 + BAND_GAP else view.y0 + bottomMargin, origBottom ?: Double.POSITIVE_INFINITY)
        return top to bottom
    }

    val plans = ArrayList<PagePlan?>()
    var queue: List<Cluster> = emptyList()
    var carryGap = 0.0
    var overflow: FlowOverflow? = null
    val splits = ArrayList<FlowSplit>()
    val last = info.size - 1
    var k = 0
    while (k < info.size || (queue.isNotEmpty() && newPages != null)) {
        val added = k > last
        val i = if (added) null else info[k]
        val view = (i ?: info[last]).p.view
        // An added copy page starts its body where the last page's did.
        val (limTop, limBottom) = if (i != null) limits(i, view)
        else if (newPages == "copy") limits(info[last], view, Double.POSITIVE_INFINITY)
        else limits(null, view)
        val items = queue + (i?.own?.map { it.copy(src = k) } ?: emptyList())
        val incoming = queue.size
        val placed = ArrayList<Cluster>()
        val out = ArrayList<Cluster>()
        var cursor = Double.POSITIVE_INFINITY
        items.forEachIndexed { n, c ->
            if (out.isNotEmpty()) {
                out.add(c)
                return@forEachIndexed
            }
            val gap = if (n == 0) 0.0 else if (n == incoming) carryGap else c.gapAbove
            val top = if (n < incoming) (if (n == 0) limTop else cursor - gap) else Math.min(c.y1, cursor - gap)
            val dy = top - c.y1
            // Only pushed content leaves (not what the user placed low); a block that doesn't fit an empty body stays.
            val mobile = n < incoming || c.pushed || Math.abs(dy) > 0.01
            if (mobile && c.y0 + dy < limBottom - 0.05 && placed.isNotEmpty() && !(k == last && newPages == null)) {
                out.add(c.copy(pushed = true))
                return@forEachIndexed
            }
            placed.add(c.copy(dy = dy))
            cursor = c.y0 + dy
        }
        val cutTable = out.firstOrNull()?.tableId
        if (cutTable != null && out[0].repeat == null) {
            // Header rows (the table's own or a repeated copy) with no row of their table under them go along with the rows.
            fun isHeader(c: Cluster): Boolean {
                val h = pages[c.src].headers[cutTable]
                return c.tableId == cutTable && (c.repeat == cutTable || (h != null && c.y0 >= h.y0 - EPS && c.y1 <= h.y1 + EPS))
            }
            while (placed.size > 1 && isHeader(placed.last())) {
                val c = placed.removeAt(placed.size - 1)
                out.add(0, c.copy(dy = 0.0, pushed = true))
            }
            if (placed.any { it.tableId == cutTable && it.repeat == null } && splits.none { it.tableId == cutTable }) splits.add(FlowSplit(cutTable, k + 1))
            // The part left before the cut ends with its table's bottom edge instead of the row line it had.
            val end = placed.last()
            val bottom = if (end.tableId == cutTable && end.repeat == null) pages[end.src].bottoms[cutTable] else null
            if (bottom != null && end.y0 > bottom.y + EPS) placed[placed.size - 1] = end.copy(bottomEdge = bottom)
        }
        val lowest = minOf0(placed.filter { it.src != k || it.pushed || Math.abs(it.dy) > 0.01 }.map { it.y0 + it.dy })
        if (k == last && newPages == null && lowest < limBottom - 0.05) {
            val pageNumber = info[last].fixed.firstOrNull { it.u.pageNumber != null }?.u?.pageNumber?.text
            overflow = FlowOverflow(k, jsRound((limBottom - lowest) * 10) / 10, pageNumber?.takeIf { it.isNotEmpty() })
        }
        val moved = placed.filter { it.src != k || Math.abs(it.dy) > 0.01 }
        val fixedMoved = i?.fixed?.any { Math.abs(it.u.orig!!.y1 - it.u.y1) > 0.01 } ?: false
        if (!added && moved.isEmpty() && out.isEmpty() && !fixedMoved) plans.add(null)
        else plans.add(pagePlan(k, i, placed, out, if (added && newPages == "copy") info[last] else null, last, opts))
        carryGap = if (out.isNotEmpty()) Math.min(MAX_GAP, Math.max(0.0, out[0].gapAbove)) else 0.0
        val head = out.firstOrNull()
        val band = if (head?.tableId != null && head.repeat == null && head.tableId in opts.repeat) pages[head.src].headers[head.tableId] else null
        if (band != null && head!!.y1 <= band.y0 + EPS) {
            out.add(0, Cluster(band.y0, band.y1, null, null, head.src, table = true, pushed = true, gapAbove = 0.0, repeat = head.tableId))
        } else if (head?.tableId != null && head.repeat == null) {
            // Without a header, the continued part starts with its table's top edge instead of the row line it had.
            val top = pages[head.src].tops[head.tableId]
            if (top != null && head.y1 < top.y - EPS) out[0] = head.copy(edge = top)
        }
        queue = out.mapIndexed { n, c -> if (n == 0) c.copy(gapAbove = 0.0) else c }
        k++
    }
    return FlowPlan(plans, if (newPages == "copy" && plans.size > info.size) last else null, Math.max(0, plans.size - info.size), null, overflow, splits)
}

private fun pagePlan(k: Int, i: PageInfo?, placed: List<Cluster>, out: List<Cluster>, template: PageInfo?, last: Int, opts: FlowOptions): PagePlan {
    val draws = ArrayList<FlowDraw>()
    fun push(d: FlowDraw) {
        val prev = draws.lastOrNull()
        // Consecutive clusters of one source with one shift: the gap between them holds nothing else of that source.
        if (prev != null && prev.repeat == null && d.repeat == null && prev.edge == null && prev.src == d.src && Math.abs(prev.dy - d.dy) < 1e-6 && prev.y0 >= d.y0) {
            prev.y0 = Math.min(prev.y0, d.y0)
        } else draws.add(d)
    }
    val all = placed + out
    fun pad(c: Cluster, idx: Int): Double {
        // Table rows share their border line with the next row, so both sides draw it.
        if (c.table) return 1.5
        val nb = listOfNotNull(all.getOrNull(idx - 1), all.getOrNull(idx + 1)).filter { it.src == c.src }
        val gaps = nb.map { x -> if (x.y0 > c.y1) x.y0 - c.y1 else c.y0 - x.y1 }
        return Math.max(0.0, Math.min(2.0, minOf0(gaps.map { it / 2 })))
    }
    val firstMoved = placed.indexOfFirst { it.src != k || Math.abs(it.dy) > 0.01 }
    val cut = if (firstMoved >= 0) placed[firstMoved] else out.firstOrNull()
    // Edits keep a box's top, so a band unit moved by a reflow is told apart by its top edge.
    fun shifted(u: FlowUnit) = Math.abs(u.orig!!.y1 - u.y1) > 0.01
    // Everything above the first moved block stays where it is, whitespace and backgrounds included.
    // Without one, only footer bands moved by the reflow below a table go back to their place.
    var stTop: Double? = null
    if (i != null && cut == null) stTop = Math.max(-1e5, maxOf0(i.fixed.filter { shifted(it.u) }.map { it.u.y1 + 1 }))
    else if (i != null && cut!!.src == k) stTop = cut.y1 + pad(cut, all.indexOfFirst { it === cut })
    if (stTop != null) draws.add(FlowDraw(stTop, 1e5, k, 0.0))
    val flowIn = ArrayList<Rect>()
    val view = (i ?: template)?.p?.view
    placed.forEachIndexed { idx, c ->
        val top = c.edge
        val bottom = c.bottomEdge
        fun edge(e: TableEdge, y: Double) = draws.add(FlowDraw(e.y - e.ext, e.y + e.ext, c.src, y + c.dy - e.y, edge = EdgeExtent(c.tableId!!, e.x0, e.x1)))
        if (c.src == k && Math.abs(c.dy) < 0.01 && stTop != null && c.y0 >= stTop - 2) {
            // Inside the part that stays (draws[0]), which then stops above the edge.
            if (bottom != null) {
                draws[0].y0 = Math.max(draws[0].y0, c.y0 + bottom.ext)
                edge(bottom, c.y0)
            }
            return@forEachIndexed
        }
        val p = pad(c, idx)
        push(FlowDraw(if (bottom != null) c.y0 + bottom.ext else c.y0 - p, if (top != null) c.y1 - top.ext else c.y1 + p, c.src, c.dy, c.repeat))
        if (top != null) edge(top, c.y1)
        if (bottom != null) edge(bottom, c.y0)
        if (c.src != k && view != null) flowIn.add(Rect(view.x0, c.y0 + c.dy, view.x1, c.y1 + c.dy))
    }
    val fixedSrc = if (template != null) last else k
    // Header and footer are drawn as whole bands (one per band and shift); nothing else lies inside them.
    val bands = LinkedHashMap<String, FlowDraw>()
    val omit = ArrayList<Rect>()
    for (f in (template ?: i)?.fixed ?: emptyList()) {
        val u = f.u
        if (template == null && stTop != null && !shifted(u) && u.y0 >= stTop - EPS) continue
        if (template != null && u.pageNumber != null && opts.pageNumbers == "omit") {
            omit.add(Rect(u.pageNumber.x0, u.y0, u.pageNumber.x1, u.y1))
            continue
        }
        val dy = u.orig!!.y1 - u.y1
        val key = "${f.band}|${jsFixedString(dy, 3)}"
        val b = bands[key]
        if (b != null) {
            b.y0 = Math.min(b.y0, u.y0 - 1)
            b.y1 = Math.max(b.y1, u.y1 + 1)
        } else bands[key] = FlowDraw(u.y0 - 1, u.y1 + 1, fixedSrc, dy)
    }
    draws.addAll(bands.values.map { b -> if (omit.isNotEmpty()) FlowDraw(b.y0, b.y1, b.src, b.dy, b.repeat, omit, b.edge) else b })
    val mergedIn = if (flowIn.isNotEmpty()) listOf(Rect(flowIn[0].x0, minOf0(flowIn.map { it.y0 }), flowIn[0].x1, maxOf0(flowIn.map { it.y1 }))) else emptyList()
    return PagePlan(draws, mergedIn, (i ?: template)?.p?.paper)
}

/** `String(Math.round(v * 1000) / 1000)`. */
private fun n3(v: Double) = JsNumber.toJsString(jsRound(v * 1000) / 1000)

private fun intersectRect(a: Rect, b: Rect): Rect {
    val r = Rect(Math.max(a.x0, b.x0), Math.max(a.y0, b.y0), Math.min(a.x1, b.x1), Math.min(a.y1, b.y1))
    return if (r.x0 > r.x1 || r.y0 > r.y1) Rect(r.x0, r.y0, r.x0, r.y0) else r
}

/** Area each image draw of a stream can paint: its box within the clipping rectangles set before it (op index → rect). */
private fun paintedImages(content: ParsedContent, images: List<ImageItem>): LinkedHashMap<Int, Rect> {
    val boxes = images.associate { it.opIndex to it.bbox }
    val out = LinkedHashMap<Int, Rect>()
    class State(val ctm: Matrix, val clip: Rect?)
    var st = State(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0), null)
    val stack = ArrayList<State>()
    var pending: Rect? = null
    var clipNext = false
    content.ops.forEachIndexed { i, op ->
        val nums = op.operands.map { (it as? Operand.Num)?.v ?: Double.NaN }
        when (op.op) {
            "q" -> stack.add(st)
            "Q" -> st = stack.removeLastOrNull() ?: st
            "cm" -> if (nums.size == 6 && nums.all { it.isFinite() }) st = State(mul(nums.toDoubleArray(), st.ctm), st.clip)
            "re" -> {
                val x = nums.getOrElse(0) { Double.NaN }
                val y = nums.getOrElse(1) { Double.NaN }
                val w = nums.getOrElse(2) { Double.NaN }
                val h = nums.getOrElse(3) { Double.NaN }
                pending = rectFromPoints(listOf(apply(st.ctm, x, y), apply(st.ctm, x + w, y), apply(st.ctm, x, y + h), apply(st.ctm, x + w, y + h)))
            }
            "W", "W*" -> clipNext = true
            "n", "f", "f*", "S", "B", "B*" -> {
                val pd = pending
                if (clipNext && pd != null) st = State(st.ctm, st.clip?.let { intersectRect(it, pd) } ?: pd)
                clipNext = false
                pending = null
            }
            "Do" -> boxes[i]?.let { b -> out[i] = st.clip?.let { intersectRect(it, b) } ?: b }
        }
    }
    return out
}

/**
 * planFlow over the pages in `order` (edit indices; the pages left out take no part), with the plan
 * mapped back to edit indices: pages added by the flow get indices from `pages.size` on.
 */
fun planFlowInOrder(pages: List<FlowPage>, order: List<Int>?, newPages: String?, opts: FlowOptions = FlowOptions()): FlowPlan {
    if (order == null) return planFlow(pages, newPages, opts)
    val plan = planFlow(order.map { pages[it] }, newPages, opts)
    fun at(pos: Int) = if (pos < order.size) order[pos] else pages.size + pos - order.size
    val out = MutableList<PagePlan?>(pages.size + plan.added) { null }
    plan.pages.forEachIndexed { pos, pp -> out[at(pos)] = pp?.let { PagePlan(it.draws.map { d -> d.withSrc(at(d.src)) }, it.flowIn, it.paper) } }
    return FlowPlan(
        out, plan.template?.let { at(it) }, plan.added, at(order.size - 1),
        plan.overflow?.let { FlowOverflow(at(it.pageIndex), it.by, it.pageNumber) },
        plan.splits.map { FlowSplit(it.tableId, at(it.pageIndex)) },
    )
}

/**
 * Writes the plan: each page that takes part becomes a Form XObject of its edited content, and the
 * pages draw clipped, translated bands of those forms. Added pages go after the last page, with the
 * last page's size and rotation.
 */
fun writeFlow(doc: PdfDocument, plan: FlowPlan) {
    val ctx = doc.context
    val srcPages = doc.pages()
    val fonts = FontCache()
    class Parsed(val bytes: ByteArray, val content: ParsedContent, val runs: List<RunInternal>, val images: Map<Int, Rect>)
    val parsed = HashMap<Int, Parsed>()
    val forms = HashMap<String, PdfRef>()
    // One form per drawn band: text outside the band is removed (clipping hides it, but text extraction
    // would still find it); its advances stay, so the rest of the line keeps its place.
    fun formOf(src: Int, y0: Double, y1: Double, omit: List<Rect>, xs: EdgeExtent?): PdfRef {
        val key = "$src|$y0|$y1|${omit.joinToString(",") { "${it.x0},${it.y0},${it.x1},${it.y1}" }}|${xs?.let { "${it.x0},${it.x1}" } ?: ""}"
        forms[key]?.let { return it }
        val page = srcPages[src]
        val p = parsed.getOrPut(src) {
            val bytes = pageContentBytes(page)
            val interp = interpretPage(ctx, src, bytes, page.node.resources(), fonts)
            val content = interp.streams.getValue("page:$src").content
            Parsed(bytes, content, interp.runs.filter { it.streamId == "page:$src" }, paintedImages(content, interp.images.filter { it.streamId == "page:$src" }))
        }
        val patch = StreamPatch()
        for (r in p.runs) {
            val mid = (r.bbox.y0 + r.bbox.y1) / 2
            val cx = (r.bbox.x0 + r.bbox.x1) / 2
            if (mid < y0 || mid > y1 || (xs != null && (cx < xs.x0 || cx > xs.x1)) || omit.any { cx >= it.x0 && cx <= it.x1 && mid >= it.y0 && mid <= it.y1 }) patch.replace[r.opIndex] = removalOp(r)
        }
        // Scans are redrawn as many image draws; drawing those outside the band too slows rendering.
        for ((i, b) in p.images) if (b.y1 < y0 || b.y0 > y1) patch.replace[i] = ""
        val mb = page.mediaBox()
        // Content pushed below the page (virtual positions) must stay inside the form's clip.
        val dict = ctx.dict(
            "Type" to PdfName.of("XObject"), "Subtype" to PdfName.of("Form"),
            "BBox" to ctx.array(PdfNumber(mb[0] - 1e4), PdfNumber(mb[1] - 1e5), PdfNumber(mb[0] + mb[2] + 1e4), PdfNumber(mb[1] + mb[3] + 1e4)),
            "Filter" to PdfName.of("FlateDecode"),
        )
        val stream = PdfRawStream(dict, deflate(if (patch.replace.isNotEmpty()) applyPatch(p.content, patch) else p.bytes))
        page.node.resources()?.let { stream.dict.set("Resources", it) }
        val ref = ctx.register(stream)
        forms[key] = ref
        return ref
    }
    val lastPage = srcPages[plan.last ?: (srcPages.size - 1)]
    // Every source is read before any page is rewritten.
    for (pp in plan.pages) for (d in pp?.draws ?: emptyList()) formOf(d.src, d.y0, d.y1, d.omit ?: emptyList(), d.edge)
    plan.pages.forEachIndexed { k, pp ->
        if (pp == null) return@forEachIndexed
        val page = srcPages.getOrNull(k)
        val xobjects = PdfDict(ctx)
        val parts = ArrayList<String>()
        val target = page ?: lastPage
        val mb = target.mediaBox()
        val x0 = mb[0] - 10
        val x1 = mb[0] + mb[2] + 10
        if (pp.paper != null) parts.add("q ${fillOp(pp.paper)} ${n3(mb[0])} ${n3(mb[1])} ${n3(mb[2])} ${n3(mb[3])} re f Q")
        pp.draws.forEachIndexed { i, d ->
            val name = "PTF$i"
            xobjects.set(name, formOf(d.src, d.y0, d.y1, d.omit ?: emptyList(), d.edge))
            val y0 = Math.max(d.y0, -1e4) + d.dy
            val y1 = Math.min(d.y1, 1e4) + d.dy
            val cx0 = d.edge?.x0 ?: x0
            val cx1 = d.edge?.x1 ?: x1
            parts.add("q ${n3(cx0)} ${n3(y0)} ${n3(cx1 - cx0)} ${n3(y1 - y0)} re W n 1 0 0 1 0 ${n3(d.dy)} cm /$name Do Q")
        }
        val contents = ctx.register(PdfRawStream(ctx.dict("Filter" to PdfName.of("FlateDecode")), deflate(parts.joinToString("\n").toByteArray(Charsets.UTF_8))))
        val resources = PdfDict(ctx)
        resources.set("XObject", xobjects)
        if (page != null) {
            page.node.set("Contents", contents)
            page.node.set("Resources", resources)
        } else {
            val added = doc.addPage(mb[2], mb[3])
            added.setMediaBox(mb[0], mb[1], mb[2], mb[3])
            lastPage.node.cropBox()?.let { added.node.set("CropBox", it) }
            val rot = lastPage.rotation()
            if (rot != 0.0) added.node.set("Rotate", PdfNumber(rot))
            added.node.set("Contents", contents)
            added.node.set("Resources", resources)
        }
    }
}

private fun shiftR(r: Rect, dy: Double) = Rect(r.x0, r.y0 + dy, r.x1, r.y1 + dy)

/** shiftDeep on a text box: every rectangle and point moves by `dy`. */
private fun shiftBox(b: TextBox, dy: Double) = TextBox(
    b.id,
    b.runs.map { r ->
        TextRun(r.id, r.pageIndex, r.text, shiftR(r.bbox, dy), r.fontRef, r.fontName, r.fontSize, r.color, r.matrix, r.charSpacing, r.wordSpacing, r.horizontalScale, r.decodable, r.contentStreamRef)
    },
    shiftR(b.bbox, dy), b.lineHeight, b.align, b.text,
)

private fun shiftCell(c: Cell, dy: Double) =
    Cell(c.row, c.col, shiftR(c.bbox, dy), c.text, c.runIds, c.fill, c.rowSpan, c.colSpan, c.covered, c.runBoxes?.map { shiftR(it, dy) }, c.images?.map { shiftR(it, dy) }, c.minSize)

private fun shiftSetup(s: TableSetup, dy: Double) = TableSetup(
    s.vertices.map { row -> row.map { MeshVertex(it.x, it.y + dy, it.snapped) } }, s.spans, s.borderWidth, s.headerRows, s.origin,
    s.raster?.let { r -> RasterLook(r.paper, r.ink, r.fills, r.inkBoxes?.map { row -> row.map { b -> b?.let { InkBox(it.x0, it.y0 + dy, it.x1, it.y1 + dy, it.line, it.ascent) } } }, r.keys) },
    s.keys,
)

/** A table with `rows` and `cells` (and the setup, unless it's dropped), every y moved by `dy`; the pattern stays. */
private fun tablePiece(t: Table, rows: List<Row>, cells: List<Cell>, bbox: Rect, setup: TableSetup?, dy: Double) = Table(
    t.id, t.pageIndex, shiftR(bbox, dy), rows.map { Row(it.index, it.y0 + dy, it.y1 + dy) }, t.cols, cells.map { shiftCell(it, dy) },
    t.borderStyle, t.bordered, t.confidence, setup?.let { shiftSetup(it, dy) }, t.pattern,
)

/**
 * Page models after the flow: every text box and table row goes where its band is drawn, keeping its
 * id (a table cut by the flow appears on both pages with its rows split, plus repeated header rows
 * on the continued part). Added pages get new models.
 */
fun flowModels(models: List<PageModel>, plan: FlowPlan): List<PageModel> {
    class Out(val m: PageModel, val textBoxes: MutableList<TextBox>, val tables: MutableList<Table>, val pageIndex: Int, val added: Boolean) {
        var flowIn: List<Rect>? = null
        var flowFrom: List<FlowFrom>? = null
    }
    val out = models.map { Out(it, it.textBoxes.toMutableList(), it.tables.toMutableList(), it.pageIndex, false) }.toMutableList()
    val lastModel = models[plan.last ?: (models.size - 1)]
    for (k in models.size until plan.pages.size) out.add(Out(lastModel, ArrayList(), ArrayList(), k, true))
    // Where each source page's content ends up: (band, destination page, dy), own fixed draws excluded.
    class Dest(val y0: Double, val y1: Double, val page: Int, val dy: Double)
    val dest = HashMap<Int, MutableList<Dest>>()
    plan.pages.forEachIndexed { k, pp ->
        for (d in pp?.draws ?: emptyList()) if (d.repeat == null && d.edge == null) dest.getOrPut(d.src) { ArrayList() }.add(Dest(d.y0, d.y1, k, d.dy))
    }
    fun whereIs(src: Int, y0: Double, y1: Double): Dest? {
        val mid = (y0 + y1) / 2
        val list = (dest[src] ?: emptyList()).filter { mid >= it.y0 && mid <= it.y1 }
        // The fixed copies on added pages repeat the source bands; the source page's own draw wins.
        return list.firstOrNull { it.page == src } ?: list.firstOrNull { it.page < models.size } ?: list.firstOrNull()
    }
    plan.pages.forEachIndexed { src, pp ->
        if (pp == null || src >= models.size) return@forEachIndexed
        val m = models[src]
        out[src].textBoxes.removeAll { b -> m.textBoxes.any { it === b } }
        out[src].tables.removeAll { t -> m.tables.any { it === t } }
        for (b in m.textBoxes) {
            val w = whereIs(src, b.bbox.y0, b.bbox.y1) ?: continue
            out[w.page].textBoxes.add(shiftBox(b, w.dy))
        }
        for (t in m.tables) {
            val parts = LinkedHashMap<Int, Pair<Double, MutableList<Row>>>()
            for (r in t.rows) {
                val w = whereIs(src, r.y0, r.y1) ?: continue
                parts.getOrPut(w.page) { w.dy to ArrayList() }.second.add(r)
            }
            for ((page, part) in parts) {
                val (dy, rows) = part
                val keep = rows.map { it.index }.toSet()
                val whole = keep.size == t.rows.size
                val bbox = Rect(t.bbox.x0, minOf0(rows.map { it.y0 }), t.bbox.x1, maxOf0(rows.map { it.y1 }))
                var moved = tablePiece(t, rows, t.cells.filter { it.row in keep }, bbox, if (!whole && page != src) null else t.setup, dy)
                val hr = headerRowsOf(t)
                val rep = plan.pages.getOrNull(page)?.draws?.firstOrNull { it.repeat == t.id }
                if (rep != null && 0 !in keep) {
                    val headRows = t.rows.filter { it.index < hr }.map { Row(it.index, it.y0 + rep.dy, it.y1 + rep.dy) }
                    val headCells = t.cells.filter { it.row < hr }.map { shiftCell(it, rep.dy) }
                    moved = Table(
                        moved.id, moved.pageIndex, Rect(moved.bbox.x0, moved.bbox.y0, moved.bbox.x1, maxOf0(listOf(moved.bbox.y1) + headRows.map { it.y1 })),
                        headRows + moved.rows, moved.cols, headCells + moved.cells, moved.borderStyle, moved.bordered, moved.confidence, moved.setup, moved.pattern,
                    )
                }
                out[page].tables.add(moved)
            }
        }
    }
    plan.pages.forEachIndexed { k, pp ->
        if (pp == null || pp.flowIn.isEmpty()) return@forEachIndexed
        out[k].flowIn = pp.flowIn
        fun inside(y0: Double, y1: Double) = pp.flowIn.any { y1 > it.y0 && y0 < it.y1 }
        val from = pp.draws.filter { it.src != k && it.repeat == null && it.edge == null && inside(it.y0 + it.dy, it.y1 + it.dy) }
        if (from.isNotEmpty()) out[k].flowFrom = from.map { FlowFrom(it.src, it.y0 + it.dy, it.y1 + it.dy, it.dy) }
    }
    return out.map { o ->
        val m = o.m
        if (o.added) PageModel(o.pageIndex, m.width, m.height, m.rotate, m.view, o.textBoxes, o.tables, emptyList(), emptyList(), emptyList(), m.editable, emptyList(), added = true, flowIn = o.flowIn, flowFrom = o.flowFrom)
        else PageModel(m.pageIndex, m.width, m.height, m.rotate, m.view, o.textBoxes, o.tables, m.backgrounds, m.rulings, m.junctions, m.editable, m.warnings, m.added, o.flowIn ?: m.flowIn, o.flowFrom ?: m.flowFrom)
    }
}
