package com.pagepatch.core.xfa

import com.pagepatch.core.pdf.PdfDocument
import java.util.IdentityHashMap

/** A field or draw of a laid-out XFA page: its path (see golden/xfa-layout), box and UI box in points from the page's top left. */
class XfaLayoutItem(val kind: String, val path: String?, val node: XfaNode, val box: DoubleArray, val ui: DoubleArray?, val value: String?, val text: String?)

/**
 * `html` and `boxes`: the page's HTML and every element's box before CSS transforms, for painting the page;
 * `transforms`: the transform of each element that has one (a, b, c, d, e, f in page pixels, y down), about its box.
 */
class XfaLayoutPage internal constructor(
    val width: Int, val height: Int, val items: List<XfaLayoutItem>, internal val html: H? = null,
    internal val boxes: Map<H, DoubleArray> = emptyMap(), internal val transforms: Map<H, DoubleArray> = emptyMap(),
)

class XfaLayout(val pages: List<XfaLayoutPage>, val warnings: List<String>)

/**
 * Lays out a bound XFA form as pdf.js 5.4.624 shows it: its worker's layout makes the pages' HTML, and the boxes
 * are those a browser gives that HTML with pdf_viewer.css, for the CSS the XFA layer uses.
 */
fun layoutXfa(form: XfaForm, fonts: XfaFontFinder): XfaLayout {
    val shown = IdentityHashMap<XfaNode, XfaItem>()
    for (it in formItems(form.form)) shown[it.node] = it
    val layouter = XfaLayouter(form, fonts)
    val pages = layouter.pages()
    val counters = HashMap<String, ArrayList<XfaNode>>()
    val paths = IdentityHashMap<XfaNode, String>()
    val out = pages.map { page ->
        val css = CssLayout()
        val boxes = css.run(page.html)
        val bounds = css.bounds
        val items = ArrayList<XfaLayoutItem>()
        fun walk(h: H, base: String?) {
            var here = base
            val node = h.attrs.node
            val name = h.attrs.xfaName
            if (node != null && name != null && "xfaPage" !in h.cls) {
                val path = paths.getOrPut(node) {
                    val key = (base?.let { "$it." } ?: "") + name
                    val ids = counters.getOrPut(key) { ArrayList() }
                    if (ids.none { it === node }) ids.add(node)
                    "$key[${ids.indexOfFirst { it === node }}]"
                }
                here = path
            }
            if (node != null && ("xfaField" in h.cls || "xfaDraw" in h.cls)) {
                val input = firstInput(h)
                val item = shown[node]
                items.add(XfaLayoutItem(
                    if ("xfaField" in h.cls) "field" else "draw", if (name != null) here else null, node, bounds.getValue(h),
                    input?.let { bounds.getValue(it) }, if (input != null) item?.value.orEmpty() else null, if (input == null) item?.text.orEmpty() else null,
                ))
            }
            for (c in h.children) walk(c, here)
        }
        walk(page.html, null)
        XfaLayoutPage(page.width, page.height, items, page.html, boxes, css.transforms)
    }
    return XfaLayout(out, (form.warnings + fonts.warnings + layouter.warnings).distinct())
}

/** The dynamic XFA form of a document laid out with the fonts of its /DR; null when it has no XFA form. */
fun layoutXfa(doc: PdfDocument): XfaLayout? = loadXfaForm(doc)?.let { layoutXfa(it, xfaFonts(doc)) }

private fun firstInput(h: H): H? {
    for (c in h.children) {
        if (c.name == "input" || c.name == "textarea" || c.name == "select") return c
        firstInput(c)?.let { return it }
    }
    return null
}

private sealed class Len {
    object Auto : Len()
    class Px(val v: Double) : Len()
    /** A percentage plus a length, as calc(100% ± Npx). */
    class Pct(val pct: Double, val plus: Double) : Len()

    fun resolve(base: Double?): Double? = when (this) {
        is Px -> v
        is Pct -> base?.let { it * pct / 100 + plus }
        Auto -> null
    }
}

private val PX = Regex("^(-?[\\d.]+(?:e-?\\d+)?)px$")
private val PCT = Regex("^(-?[\\d.]+)%$")
private val CALC = Regex("^calc\\((-?[\\d.]+)%\\s*([+-])\\s*(-?[\\d.]+(?:e-?\\d+)?)px\\)$")

private fun len(s: String?): Len? {
    val t = s?.trim() ?: return null
    if (t == "auto") return Len.Auto
    if (t == "0") return Len.Px(0.0)
    PX.find(t)?.let { return Len.Px(it.groupValues[1].toDouble()) }
    PCT.find(t)?.let { return Len.Pct(it.groupValues[1].toDouble(), 0.0) }
    CALC.find(t)?.let { val v = it.groupValues[3].toDouble(); return Len.Pct(it.groupValues[1].toDouble(), if (it.groupValues[2] == "-") -v else v) }
    return Len.Auto
}

private fun sides(s: String?): DoubleArray {
    val v = s?.trim()?.split(Regex("\\s+"))?.map { (len(it) as? Len.Px)?.v ?: 0.0 } ?: return DoubleArray(4)
    return when (v.size) {
        1 -> doubleArrayOf(v[0], v[0], v[0], v[0])
        2 -> doubleArrayOf(v[0], v[1], v[0], v[1])
        3 -> doubleArrayOf(v[0], v[1], v[2], v[1])
        else -> doubleArrayOf(v[0], v[1], v[2], v[3])
    }
}

/** The used values of the properties that place boxes, from pdf_viewer.css's XFA rules and the inline style. */
private class Cs {
    var display = "block"
    var direction = "row"
    var alignItems = "stretch"
    var alignSelf: String? = null
    var justify = "flex-start"
    var position = "static"
    var width: Len = Len.Auto
    var height: Len = Len.Auto
    var minWidth: Len = Len.Auto
    var minHeight: Len = Len.Auto
    var maxWidth: Len = Len.Auto
    var maxHeight: Len = Len.Auto
    var left: Len = Len.Auto
    var top: Len = Len.Auto
    var padding = DoubleArray(4)
    var margin = DoubleArray(4)
    var grow = 0.0
    var shrink = 1.0
    var basis: Len = Len.Auto
    val flex get() = display == "flex"
    val row get() = direction.startsWith("row")
    val reverse get() = direction.endsWith("reverse")
}

private val REPLACED = setOf("input", "select", "textarea", "button", "img", "svg")

private val IDENTITY = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

/** The affine [m] · [n]: [n] applies first. */
internal fun affine(m: DoubleArray, n: DoubleArray) = doubleArrayOf(
    m[0] * n[0] + m[2] * n[1], m[1] * n[0] + m[3] * n[1], m[0] * n[2] + m[2] * n[3], m[1] * n[2] + m[3] * n[3],
    m[0] * n[4] + m[2] * n[5] + m[4], m[1] * n[4] + m[3] * n[5] + m[5],
)

private val TRANSFORM_FN = Regex("(translate|rotate)\\(([^)]*)\\)")

/** A CSS `transform` (translate and rotate, as pdf.js writes them) about its origin, for a box at x, y of size w, h. */
private fun cssTransform(transform: String, origin: String?, b: DoubleArray): DoubleArray? {
    var m = IDENTITY
    for (f in TRANSFORM_FN.findAll(transform)) {
        val args = f.groupValues[2].split(",").map { it.trim() }
        m = affine(m, when (f.groupValues[1]) {
            "translate" -> {
                fun arg(i: Int, size: Double) = args.getOrNull(i)?.let { a -> (len(a) as? Len.Pct)?.resolve(size) ?: (len(a) as? Len.Px)?.v } ?: 0.0
                doubleArrayOf(1.0, 0.0, 0.0, 1.0, arg(0, b[2]), arg(1, b[3]))
            }
            else -> {
                val deg = args[0].removeSuffix("deg").toDoubleOrNull() ?: 0.0
                // Exact for quarter turns, as a browser's matrix is.
                val q = Math.floorMod(Math.round(deg).toInt(), 360)
                val (cos, sin) = if (deg % 90 == 0.0) when (q) { 90 -> 0.0 to 1.0; 180 -> -1.0 to 0.0; 270 -> 0.0 to -1.0; else -> 1.0 to 0.0 }
                    else Math.toRadians(deg).let { Math.cos(it) to Math.sin(it) }
                doubleArrayOf(cos, sin, -sin, cos, 0.0, 0.0)
            }
        })
    }
    if (m.contentEquals(IDENTITY)) return null
    val (ox, oy) = if (origin?.trim() == "top left") 0.0 to 0.0 else b[2] / 2 to b[3] / 2
    val x = b[0] + ox
    val y = b[1] + oy
    return affine(doubleArrayOf(1.0, 0.0, 0.0, 1.0, x, y), affine(m, doubleArrayOf(1.0, 0.0, 0.0, 1.0, -x, -y)))
}

private class CssLayout {
    private val rel = IdentityHashMap<H, DoubleArray>()
    private val parents = IdentityHashMap<H, H>()
    private val styles = IdentityHashMap<H, Cs>()
    /** Every element's box as getBoundingClientRect gives it: its transformed box's bounds. */
    val bounds = IdentityHashMap<H, DoubleArray>()
    val transforms = IdentityHashMap<H, DoubleArray>()

    fun run(page: H): Map<H, DoubleArray> {
        index(page)
        val (w, h) = layout(page, null, null, null, null, null)
        rel[page] = doubleArrayOf(0.0, 0.0, w, h)
        val abs = IdentityHashMap<H, DoubleArray>()
        fun walk(e: H, x: Double, y: Double, outer: DoubleArray) {
            val r = rel[e] ?: return
            val b = doubleArrayOf(x + r[0], y + r[1], r[2], r[3])
            abs[e] = b
            var m = outer
            e.style["transform"]?.let { t -> cssTransform(t, e.style["transformOrigin"], b)?.let { transforms[e] = it; m = affine(outer, it) } }
            bounds[e] = if (m === IDENTITY) b else {
                val xs = DoubleArray(4)
                val ys = DoubleArray(4)
                for ((i, c) in listOf(b[0] to b[1], b[0] + b[2] to b[1], b[0] to b[1] + b[3], b[0] + b[2] to b[1] + b[3]).withIndex()) {
                    xs[i] = m[0] * c.first + m[2] * c.second + m[4]
                    ys[i] = m[1] * c.first + m[3] * c.second + m[5]
                }
                doubleArrayOf(xs.min(), ys.min(), xs.max() - xs.min(), ys.max() - ys.min())
            }
            for (c in e.children) walk(c, b[0], b[1], m)
        }
        walk(page, 0.0, 0.0, IDENTITY)
        return abs
    }

    private fun index(e: H) { for (c in e.children) { parents[c] = e; index(c) } }

    private fun flex(cs: Cs, dir: String, align: String) { cs.display = "flex"; cs.direction = dir; cs.alignItems = align }

    private fun cs(e: H): Cs = styles.getOrPut(e) {
        val cs = Cs()
        val parent = parents[e]
        val pc = parent?.cls.orEmpty()
        fun inTable(): Boolean { var p = parents[e]; while (p != null) { if ("xfaTable" in p.cls) return true; p = parents[p] }; return false }
        for (c in e.cls) when (c) {
            "xfaPage", "xfaPosition", "xfaArea" -> cs.position = "relative"
            "xfaContentarea", "xfaBorder" -> cs.position = "absolute"
            "xfaCaption" -> { cs.grow = 0.0; cs.shrink = 0.0 }
            "xfaCaptionForCheckButton" -> { cs.grow = 1.0; cs.shrink = 1.0 }
            "xfaLabel", "xfaWrapped", "xfaButton", "xfaRich", "xfaImage" -> { cs.width = Len.Pct(100.0, 0.0); cs.height = Len.Pct(100.0, 0.0) }
            "xfaLink" -> { cs.width = Len.Pct(100.0, 0.0); cs.height = Len.Pct(100.0, 0.0); cs.position = "absolute"; cs.left = Len.Px(0.0); cs.top = Len.Px(0.0) }
            "xfaTextfield", "xfaSelect" -> { cs.width = Len.Pct(100.0, 0.0); cs.height = Len.Pct(100.0, 0.0); cs.grow = 1.0; cs.shrink = 1.0 }
            "xfaCheckbox", "xfaRadio" -> { cs.width = Len.Pct(100.0, 0.0); cs.height = Len.Pct(100.0, 0.0); cs.grow = 0.0; cs.shrink = 0.0 }
        }
        for (c in e.cls) when (c) {
            "xfaLeft" -> flex(cs, "row", "center")
            "xfaRight" -> flex(cs, "row-reverse", "center")
            "xfaTop" -> flex(cs, "column", "flex-start")
            "xfaBottom" -> flex(cs, "column-reverse", "flex-start")
            "xfaLrTb", "xfaRlTb", "xfaTb", "xfaTable" -> flex(cs, "column", "stretch")
            "xfaLr" -> flex(cs, "row", "stretch")
            "xfaRl" -> flex(cs, "row-reverse", "stretch")
            "xfaValignMiddle" -> flex(cs, "row", "center")
            "xfaRow" -> if (inTable()) flex(cs, "row", "stretch")
            "xfaRlRow" -> if (inTable()) { flex(cs, "row-reverse", "stretch"); cs.grow = 1.0; cs.shrink = 1.0; cs.basis = Len.Px(0.0) }
        }
        val topOrBottom = "xfaTop" in pc || "xfaBottom" in pc
        if (topOrBottom && ("xfaCaption" in e.cls || "xfaCaptionForCheckButton" in e.cls)) cs.width = Len.Pct(100.0, 0.0)
        if (topOrBottom && ("xfaTextfield" in e.cls || "xfaSelect" in e.cls)) { cs.grow = 0.0; cs.shrink = 1.0 }
        if (e.name == "div" && "xfaRlRow" in pc && inTable()) { cs.grow = 1.0; cs.shrink = 1.0; cs.basis = Len.Px(0.0) }
        val s = e.style
        s["display"]?.let { if (it == "flex") cs.display = "flex" else if (it == "none") cs.display = "none" }
        s["flexDirection"]?.let { cs.direction = it }
        s["justifyContent"]?.let { cs.justify = it }
        s["alignSelf"]?.let { cs.alignSelf = it }
        s["position"]?.let { cs.position = it }
        len(s["width"])?.let { cs.width = it }
        len(s["height"])?.let { cs.height = it }
        len(s["minWidth"])?.let { cs.minWidth = it }
        len(s["minHeight"])?.let { cs.minHeight = it }
        len(s["maxWidth"])?.let { cs.maxWidth = it }
        len(s["maxHeight"])?.let { cs.maxHeight = it }
        len(s["left"])?.let { cs.left = it }
        len(s["top"])?.let { cs.top = it }
        s["padding"]?.let { cs.padding = sides(it) }
        s["paddingTop"]?.let { cs.padding[0] = (len(it) as? Len.Px)?.v ?: 0.0 }
        s["paddingRight"]?.let { cs.padding[1] = (len(it) as? Len.Px)?.v ?: 0.0 }
        s["paddingBottom"]?.let { cs.padding[2] = (len(it) as? Len.Px)?.v ?: 0.0 }
        s["paddingLeft"]?.let { cs.padding[3] = (len(it) as? Len.Px)?.v ?: 0.0 }
        s["margin"]?.let { cs.margin = sides(it) }
        cs
    }

    private fun clampW(cs: Cs, w: Double, cb: Double?): Double {
        var v = w
        cs.maxWidth.resolve(cb)?.let { v = minOf(v, it) }
        cs.minWidth.resolve(cb)?.let { v = maxOf(v, it) }
        return v
    }

    private fun clampH(cs: Cs, h: Double, cb: Double?): Double {
        var v = h
        cs.maxHeight.resolve(cb)?.let { v = minOf(v, it) }
        cs.minHeight.resolve(cb)?.let { v = maxOf(v, it) }
        return v
    }

    /**
     * Lays out `e` and its descendants; returns its border-box size. `cbW`/`cbH` resolve percentages (null when
     * indefinite), `fixedW`/`fixedH` are sizes a flex container gave it, `availW` is the width a block fills.
     */
    private fun layout(e: H, cbW: Double?, cbH: Double?, fixedW: Double?, fixedH: Double?, availW: Double?): Pair<Double, Double> {
        val cs = cs(e)
        if (cs.display == "none") return 0.0 to 0.0
        val replaced = e.name in REPLACED
        val padH = cs.padding[1] + cs.padding[3]
        val padV = cs.padding[0] + cs.padding[2]
        var w = fixedW ?: cs.width.resolve(cbW)?.let { clampW(cs, it, cbW) }
            ?: if (!replaced && cs.position != "absolute" && availW != null) clampW(cs, availW - cs.margin[1] - cs.margin[3], cbW) else null
        var h = fixedH ?: cs.height.resolve(cbH)?.let { clampH(cs, it, cbH) }
        val inFlow = e.children.filter { cs(it).position != "absolute" && cs(it).display != "none" }
        var contentW = 0.0
        var contentH = 0.0
        if (cs.flex) {
            val (cw, ch) = flexLayout(e, cs, inFlow, w?.let { it - padH }, h?.let { it - padV })
            contentW = cw
            contentH = ch
        } else if (!replaced || e.name == "button") {
            var y = cs.padding[0]
            val inner = w?.let { it - padH }
            for (c in inFlow) {
                val ccs = cs(c)
                val (cw, ch) = layout(c, inner, h?.let { it - padV }, null, null, inner)
                place(c, ccs, cs.padding[3] + ccs.margin[3], y + ccs.margin[0], cw, ch)
                y += ccs.margin[0] + ch + ccs.margin[2]
                contentW = maxOf(contentW, ccs.margin[3] + cw + ccs.margin[1])
            }
            contentH = y - cs.padding[0]
        }
        if (w == null) w = clampW(cs, if (replaced) padH else contentW + padH, cbW)
        if (h == null) h = clampH(cs, if (replaced) padV else contentH + padV, cbH)
        for (c in e.children) {
            val ccs = cs(c)
            if (ccs.position != "absolute" || ccs.display == "none") continue
            val cw = ccs.width.resolve(w)
            val ch = ccs.height.resolve(h)
            val (bw, bh) = layout(c, w, h, cw?.let { clampW(ccs, it, w) }, ch?.let { clampH(ccs, it, h) }, null)
            rel[c] = doubleArrayOf((ccs.left.resolve(w) ?: cs.padding[3]) + ccs.margin[3], (ccs.top.resolve(h) ?: cs.padding[0]) + ccs.margin[0], bw, bh)
        }
        return w to h
    }

    /** Records an in-flow child's box, moved by its offsets when it is relatively positioned. */
    private fun place(c: H, ccs: Cs, x: Double, y: Double, w: Double, h: Double) {
        val dx = if (ccs.position == "relative") ccs.left.resolve(null) ?: 0.0 else 0.0
        val dy = if (ccs.position == "relative") ccs.top.resolve(null) ?: 0.0 else 0.0
        rel[c] = doubleArrayOf(x + dx, y + dy, w, h)
    }

    /** A single-line flex layout (no wrap) of the items in a content box; returns the content box's size. */
    private fun flexLayout(e: H, cs: Cs, items: List<H>, innerW: Double?, innerH: Double?): Pair<Double, Double> {
        val row = cs.row
        val mainSize = if (row) innerW else innerH
        val crossSize = if (row) innerH else innerW
        class Item(val h: H, val s: Cs) {
            val mMain = if (row) s.margin[3] + s.margin[1] else s.margin[0] + s.margin[2]
            val mCross = if (row) s.margin[0] + s.margin[2] else s.margin[3] + s.margin[1]
            val align = (s.alignSelf ?: "auto").let { if (it == "auto") cs.alignItems else it }
            val crossLen = if (row) s.height else s.width
            val stretch = align == "stretch" && crossLen is Len.Auto
            var base = 0.0
            var main = 0.0
            var cross = 0.0
        }
        val list = items.map { Item(it, cs(it)) }
        fun measure(it: Item, main: Double?, cross: Double?): Pair<Double, Double> =
            if (row) layout(it.h, innerW, innerH, main, cross, null) else layout(it.h, innerW, innerH, cross, main, null)
        for (it in list) {
            val crossFixed = it.crossLen.resolve(crossSize) ?: if (it.stretch && crossSize != null) crossSize - it.mCross else null
            val mainLen = if (row) it.s.width else it.s.height
            it.base = it.s.basis.takeUnless { b -> b is Len.Auto }?.resolve(mainSize) ?: mainLen.resolve(mainSize) ?: run {
                val (w, h) = measure(it, null, crossFixed)
                if (row) w else h
            }
        }
        val used = list.sumOf { it.base + it.mMain }
        val containerMain = mainSize ?: used
        val free = containerMain - used
        if (free > 0) {
            val grow = list.sumOf { it.s.grow }
            for (it in list) it.main = it.base + if (grow > 0) free * it.s.grow / grow else 0.0
        } else if (free < 0) {
            val scaled = list.sumOf { it.s.shrink * it.base }
            for (it in list) it.main = maxOf(0.0, it.base + if (scaled > 0) free * it.s.shrink * it.base / scaled else 0.0)
        } else {
            for (it in list) it.main = it.base
        }
        for (it in list) {
            val crossFixed = it.crossLen.resolve(crossSize) ?: if (it.stretch && crossSize != null) crossSize - it.mCross else null
            val (w, h) = measure(it, it.main, crossFixed)
            it.cross = if (row) h else w
        }
        val containerCross = crossSize ?: (list.maxOfOrNull { it.cross + it.mCross } ?: 0.0)
        if (crossSize == null) for (it in list) if (it.stretch) {
            measure(it, it.main, containerCross - it.mCross)
            it.cross = containerCross - it.mCross
        }
        val left = containerMain - list.sumOf { it.main + it.mMain }
        var offset = when (cs.justify) { "center" -> left / 2; "end", "flex-end" -> left; else -> 0.0 }
        for (it in list) {
            val start = if (row) it.s.margin[3] else it.s.margin[0]
            val mainPos = if (cs.reverse) containerMain - offset - (it.mMain - start) - it.main else offset + start
            offset += it.main + it.mMain
            val crossStart = if (row) it.s.margin[0] else it.s.margin[3]
            val crossPos = crossStart + when (it.align) {
                "center" -> (containerCross - it.cross - it.mCross) / 2
                "end", "flex-end" -> containerCross - it.cross - it.mCross
                else -> 0.0
            }
            val x = cs.padding[3] + if (row) mainPos else crossPos
            val y = cs.padding[0] + if (row) crossPos else mainPos
            place(it.h, it.s, x, y, if (row) it.main else it.cross, if (row) it.cross else it.main)
        }
        return if (row) containerMain to containerCross else containerCross to containerMain
    }
}
