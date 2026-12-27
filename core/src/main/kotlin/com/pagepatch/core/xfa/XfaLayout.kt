package com.pagepatch.core.xfa

import java.util.IdentityHashMap

/** An element of the HTML pdf.js's XFA layout builds; its attributes object can be shared, as in pdf.js. */
internal class Attrs {
    val cls = ArrayList<String>()
    var style = LinkedHashMap<String, String>()
    var xfaName: String? = null
    /** The form node the element is made for (pdf.js's id, the node's uid). */
    var node: XfaNode? = null
}

internal class H(var name: String, val attrs: Attrs = Attrs(), val children: MutableList<H> = ArrayList()) {
    val cls get() = attrs.cls
    val style get() = attrs.style
}

private class Res(val success: Boolean, val html: H?, val bbox: DoubleArray?, val breakNode: Brk? = null) {
    val isBreak get() = breakNode != null
    companion object {
        val FAILURE = Res(false, null, null)
        val EMPTY = Res(true, null, null)
    }
}

private class Space(val width: Double, val height: Double)

/** A breakBefore or breakAfter, from its element or from a break element, with what handleBreak found ([handled] is its [$extra]). */
private class Brk(val owner: XfaNode, val targetType: String, val target: String, val startNew: Boolean, val leader: String, val trailer: String) {
    var handled = false
    var targetArea: XfaNode? = null
    var index = 0
}

/** An overflow's leader and trailer, and whether the next page owes them. */
private class Ovf(val target: XfaNode?, val leader: XfaNode?, val trailer: XfaNode?) {
    var addLeader = false
    var addTrailer = false
}

/** A container's layout state, pdf.js's [$extra]. */
private class Extra {
    var children = ArrayList<H>()
    var line: H? = null
    var attrs = Attrs()
    var attempt = 0
    var numberInLine = 0
    var available = Space(0.0, 0.0)
    var width = 0.0
    var height = 0.0
    var prevHeight = 0.0
    var currentWidth = 0.0
    var gen: Int? = null
    var genList: List<XfaNode> = emptyList()
    var failingNode: XfaNode? = null
    var splittable: Boolean? = null
    var columnWidths: List<Double>? = null
    var currentColumn = 0
    var space: Space? = null
    var numberOfUse = 0
    var pageIndex = -1
    var pageSetIndex = -1
    var afterBreakAfter = false
}

private val LAYOUTS = arrayOf("position", "lr-tb", "rl-row", "rl-tb", "row", "table", "tb")
private const val MAX_ATTEMPTS_FOR_LRTB_LAYOUT = 2
private const val MAX_EMPTY_PAGES = 3
private const val ERROR = 2

/** The template properties the layout reads and changes (w, h, x, y are rewritten as pdf.js rewrites them). */
private class Props(n: XfaNode) {
    var w: Double? = n.attr("w").takeUnless { it.isNullOrEmpty() }?.let { measurement(it) }
    var h: Double? = n.attr("h").takeUnless { it.isNullOrEmpty() }?.let { measurement(it) }
    var x = measurement(n.attr("x"), "0pt")
    var y = measurement(n.attr("y"), "0pt")
    val minW = measurement(n.attr("minW"), "0pt")
    val minH = measurement(n.attr("minH"), "0pt")
    val maxW = measurement(n.attr("maxW"), "0pt")
    val maxH = measurement(n.attr("maxH"), "0pt")
    val layout: String? = if (n.name == "subform" || n.name == "exclGroup") option(n.attr("layout"), *LAYOUTS) else null
    val presence = option(n.attr("presence"), "visible", "hidden", "inactive", "invisible")
    val hAlign = option(n.attr("hAlign"), "left", "center", "justify", "justifyAll", "radix", "right")
    val anchorType = option(n.attr("anchorType"), "topLeft", "bottomCenter", "bottomLeft", "bottomRight", "middleCenter", "middleLeft", "middleRight", "topCenter", "topRight")
    // pdf.js keeps any multiple of 90, so 360, 450 or -90 give NaN boxes there; here they are the quarter turn they are.
    val rotate = n.attr("rotate")?.trim()?.toIntOrNull()?.takeIf { it % 90 == 0 }?.let { it.mod(360) } ?: 0
    val colSpan = n.attr("colSpan")?.trim()?.let { Regex("^[+-]?\\d+").find(it)?.value?.toIntOrNull() }?.takeIf { it >= 1 || it == -1 } ?: 1
    val columnWidths: List<Double> = n.attr("columnWidths").orEmpty().trim().split(Regex("\\s+")).map { if (it == "-1") -1.0 else measurement(it) }
    var extra: Extra? = null
    var captionExtra: TextLayout? = null
    var flow: Flow? = null
}

private class Flow(val breakBefore: Brk?, val breakAfter: Brk?, val overflow: Ovf?)

private class TextLayout(val w: Double?, val h: Double?, val isBroken: Boolean)

private class Dims(val w: Double, val h: Double)

/** One laid-out page: its size (as pdf.js gives it, whole points) and its HTML. */
internal class XfaHtmlPage(val width: Int, val height: Int, val html: H)

/**
 * pdf.js's XFA layout (template.js $toHTML, layout.js, html_utils.js) on the bound form: the pages as the HTML
 * pdf.js builds, before the browser lays it out. Scripts are not run here.
 */
internal class XfaLayouter(private val form: XfaForm, private val fonts: XfaFontFinder) {
    private val template = form.form
    private val props = IdentityHashMap<XfaNode, Props>()
    val warnings = LinkedHashSet<String>()

    private var firstUnsplittable: XfaNode? = null
    private var noLayoutFailure = false
    private var currentContentArea: XfaNode? = null
    private var currentPageArea: XfaNode? = null
    private var overflowNode: Ovf? = null
    // handleOverflow lays a leader or trailer out as if it were the overflowing subform's child.
    private val parentOverride = IdentityHashMap<XfaNode, XfaNode>()
    private var pageNumber = 1
    private val paraStack = ArrayList<XfaNode?>()

    private fun p(n: XfaNode) = props.getOrPut(n) { Props(n) }
    private fun child(n: XfaNode, name: String) = n.children.firstOrNull { it.ns == XfaNs.TEMPLATE && it.name == name }
    private fun subformParent(n: XfaNode): XfaNode {
        parentOverride[n]?.let { return it }
        val parent = n.parent!!
        return if (parent.name == "subformSet") subformParent(parent) else parent
    }
    private fun contained(n: XfaNode): List<XfaNode> = n.children.flatMap { if (it.name == "subformSet") contained(it) else listOf(it) }

    private class Margin(val top: Double, val right: Double, val bottom: Double, val left: Double)
    private fun margin(n: XfaNode): Margin? = child(n, "margin")?.let {
        Margin(measurement(it.attr("topInset"), "0"), measurement(it.attr("rightInset"), "0"), measurement(it.attr("bottomInset"), "0"), measurement(it.attr("leftInset"), "0"))
    }
    private fun marginStyle(m: Margin) = "${measureToString(m.top)} ${measureToString(m.right)} ${measureToString(m.bottom)} ${measureToString(m.left)}"

    // $pushPara pushes even a missing para; $popPara pops only when there is one.
    private fun pushPara(n: XfaNode) { paraStack.add(child(n, "para")) }
    private fun popPara(n: XfaNode) { if (child(n, "para") != null) paraStack.removeAt(paraStack.size - 1) }

    fun pages(): List<XfaHtmlPage> {
        val root = template.children.firstOrNull { it.name == "subform" } ?: return emptyList()
        if (template.children.count { it.name == "subform" } > 1) warnings.add("XFA - Several subforms in template node: please file a bug.")
        unsupported(root)
        val pageSet = child(root, "pageSet") ?: return emptyList()
        cleanPage(pageSet)
        var pageArea = pageSet.children.firstOrNull { it.name == "pageArea" } ?: return emptyList()
        p(pageArea).extra = Extra().also { it.numberOfUse = 1 }
        p(pageArea.parent!!).extra = Extra().also { it.numberOfUse = 1; it.pageIndex = pageArea.parent!!.children("pageArea").indexOf(pageArea); it.pageSetIndex = 0 }
        val out = ArrayList<H>()
        var hasSomething = true
        var hasSomethingCounter = 0
        var leader: XfaNode? = null
        var trailer: XfaNode? = null
        var startIndex = 0
        while (true) {
            if (!hasSomething) {
                out.removeAt(out.size - 1)
                if (++hasSomethingCounter == MAX_EMPTY_PAGES) {
                    warnings.add("XFA - Something goes wrong: please file a bug.")
                    return finish(out)
                }
            } else {
                hasSomethingCounter = 0
            }
            var targetPageArea: XfaNode? = null
            currentPageArea = pageArea
            val page = pageAreaHtml(pageArea)
            out.add(page)
            val pageSpace = p(pageArea).extra!!.space ?: Space(0.0, 0.0)
            leader?.let { noLayoutFailure = true; toHTML(it, pageSpace).html?.let { h -> page.children.add(h) }; leader = null }
            trailer?.let { noLayoutFailure = true; toHTML(it, pageSpace).html?.let { h -> page.children.add(h) }; trailer = null }
            val contentAreas = pageArea.children("contentArea")
            val htmlContentAreas = page.children.filter { "xfaContentarea" in it.cls }
            hasSomething = false
            firstUnsplittable = null
            noLayoutFailure = false
            fun flush(i: Int) {
                flushHTML(root)?.let {
                    hasSomething = hasSomething || it.children.isNotEmpty()
                    htmlContentAreas[i].children.add(it)
                }
            }
            var i = startIndex
            while (i < contentAreas.size) {
                val ca = contentAreas[i]
                currentContentArea = ca
                val space = Space(p(ca).w ?: 0.0, p(ca).h ?: 0.0)
                startIndex = 0
                leader?.let { toHTML(it, space).html?.let { h -> htmlContentAreas[i].children.add(h) }; leader = null }
                trailer?.let { toHTML(it, space).html?.let { h -> htmlContentAreas[i].children.add(h) }; trailer = null }
                val html = toHTML(root, space)
                if (html.success) {
                    if (html.html != null) {
                        hasSomething = hasSomething || html.html.children.isNotEmpty()
                        htmlContentAreas[i].children.add(html.html)
                    } else if (!hasSomething && out.size > 1) {
                        out.removeAt(out.size - 1)
                    }
                    return finish(out)
                }
                val brk = html.breakNode
                if (brk != null) {
                    flush(i)
                    if (brk.targetType == "auto") { i++; continue }
                    if (brk.leader.isNotEmpty()) leader = search(brk.leader, brk.owner)?.firstOrNull()
                    if (brk.trailer.isNotEmpty()) trailer = search(brk.trailer, brk.owner)?.firstOrNull()
                    when {
                        brk.targetType == "pageArea" -> { targetPageArea = brk.targetArea; i = contentAreas.size }
                        brk.targetArea == null -> i = brk.index + 1
                        else -> { targetPageArea = brk.targetArea; startIndex = brk.index + 1; i = contentAreas.size }
                    }
                    continue
                }
                val overflow = overflowNode
                if (overflow != null) {
                    overflowNode = null
                    val target = overflow.target
                    overflow.addLeader = overflow.leader != null
                    overflow.addTrailer = overflow.trailer != null
                    flush(i)
                    val currentIndex = i
                    i = contentAreas.size
                    if (target?.name == "pageArea") {
                        targetPageArea = target
                    } else if (target?.name == "contentArea") {
                        val index = contentAreas.indexOf(target)
                        if (index != -1) {
                            if (index > currentIndex) i = index else startIndex = index
                        } else {
                            targetPageArea = target.parent
                            startIndex = target.parent!!.children("contentArea").indexOf(target)
                        }
                    }
                    continue
                }
                flush(i)
                i++
            }
            pageNumber += 1
            if (targetPageArea != null) {
                if (isUsablePage(targetPageArea)) p(targetPageArea).extra!!.numberOfUse += 1 else targetPageArea = null
            }
            pageArea = targetPageArea ?: nextPage(pageArea)
        }
    }

    private fun finish(pages: List<H>) = pages.map { XfaHtmlPage(jsParseInt(it.style["width"]), jsParseInt(it.style["height"]), it) }

    private fun jsParseInt(s: String?) = s?.let { Regex("^[+-]?\\d+").find(it.trim())?.value?.toIntOrNull() } ?: 0

    private fun unsupported(n: XfaNode) {
        if (n.ns == XfaNs.TEMPLATE) {
            if (n.name == "break" && !n.attr("overflowTarget").isNullOrEmpty()) warnings.add("XFA layout - break overflowTarget is not supported yet")
        }
        for (c in n.children) unsupported(c)
    }

    /** Template.$searchNode: `#id` names a node by its id, anything else is a SOM expression from [container]. */
    private fun search(expr: String, container: XfaNode): List<XfaNode>? {
        if (expr.startsWith("#")) {
            val id = expr.substring(1)
            fun find(n: XfaNode): XfaNode? = if (n.attr("id") == id) n else n.children.firstNotNullOfOrNull { find(it) }
            return find(template)?.let { listOf(it) }
        }
        return searchNode(form.doc, container, expr, true, template)
    }

    private fun flow(n: XfaNode): Flow = p(n).flow ?: run {
        fun brk(el: XfaNode) = Brk(n, option(el.attr("targetType"), "auto", "contentArea", "pageArea"), el.attr("target").orEmpty(),
            el.attr("startNew")?.trim() == "1", el.attr("leader").orEmpty(), el.attr("trailer").orEmpty())
        val befores = n.children("breakBefore").map(::brk).toMutableList()
        val afters = n.children("breakAfter").map(::brk).toMutableList()
        child(n, "break")?.let { b ->
            val startNew = b.attr("startNew")?.trim() == "1"
            fun type(a: String) = option(b.attr(a), "auto", "contentArea", "pageArea", "pageEven", "pageOdd")
            if (type("after") != "auto" || !b.attr("afterTarget").isNullOrEmpty()) afters.add(Brk(n, type("after"), b.attr("afterTarget").orEmpty(), startNew, "", ""))
            if (type("before") != "auto" || !b.attr("beforeTarget").isNullOrEmpty()) befores.add(Brk(n, type("before"), b.attr("beforeTarget").orEmpty(), startNew, "", ""))
        }
        if (befores.size > 1 || afters.size > 1) warnings.add("XFA - Several breakBefore or breakAfter in subforms: please file a bug.")
        val overflow = child(n, "overflow")?.let { o ->
            fun find(a: String) = o.attr(a).takeUnless { it.isNullOrEmpty() }?.let { search(it, n)?.firstOrNull() }
            Ovf(find("target"), find("leader"), find("trailer"))
        }
        Flow(befores.firstOrNull(), afters.firstOrNull(), overflow).also { p(n).flow = it }
    }

    /** layout.js handleBreak: whether [b] moves the layout on, and to which page area or content area. */
    private fun handleBreak(b: Brk): Boolean {
        if (b.handled) return false
        b.handled = true
        if (b.targetType == "auto") return false
        var target: XfaNode? = null
        if (b.target.isNotEmpty()) target = search(b.target, b.owner)?.firstOrNull() ?: return false
        if (b.targetType == "pageArea") {
            if (target?.name != "pageArea") target = null
            if (b.startNew) { b.targetArea = target ?: currentPageArea; return true }
            if (target != null && target !== currentPageArea) { b.targetArea = target; return true }
            return false
        }
        if (target?.name != "contentArea") target = null
        val pageArea = target?.parent
        var nextPageArea = pageArea
        val index: Int
        if (b.startNew) {
            if (target != null) {
                val areas = pageArea!!.children("contentArea")
                val indexForCurrent = areas.indexOf(currentContentArea)
                val indexForTarget = areas.indexOf(target)
                if (indexForCurrent != -1 && indexForCurrent < indexForTarget) nextPageArea = null
                index = indexForTarget - 1
            } else {
                index = currentPageArea!!.children("contentArea").indexOf(currentContentArea)
            }
        } else if (target != null && target !== currentContentArea) {
            index = pageArea!!.children("contentArea").indexOf(target) - 1
            nextPageArea = if (pageArea === currentPageArea) null else pageArea
        } else {
            return false
        }
        b.targetArea = nextPageArea
        b.index = index
        return true
    }

    private fun handleOverflow(n: XfaNode, extraNode: XfaNode, space: Space) {
        val saved = noLayoutFailure
        val savedParent = parentOverride.put(extraNode, n)
        noLayoutFailure = true
        val res = toHTML(extraNode, space)
        res.html?.let { addHTML(n, it, res.bbox) }
        noLayoutFailure = saved
        if (savedParent == null) parentOverride.remove(extraNode) else parentOverride[extraNode] = savedParent
    }

    private fun cleanPage(pageSet: XfaNode) {
        for (c in pageSet.children) when (c.name) {
            "pageArea" -> p(c).extra = null
            "pageSet" -> cleanPage(c)
        }
    }

    private fun occurMax(n: XfaNode): Int? = if (child(n, "occur") == null) null else occurOf(n)?.max

    private fun isUsablePage(n: XfaNode): Boolean {
        val e = p(n).extra
        if (n.name == "pageArea" && e == null) { p(n).extra = Extra(); return true }
        val max = occurMax(n)
        return max == null || max == -1 || e!!.numberOfUse < max
    }

    private fun nextPage(n: XfaNode): XfaNode {
        if (n.name == "pageArea") {
            if (p(n).extra == null) p(n).extra = Extra()
            val parent = n.parent!!
            if (option(parent.attr("relation"), "orderedOccurrence", "duplexPaginated", "simplexPaginated") == "orderedOccurrence" && isUsablePage(n)) {
                p(n).extra!!.numberOfUse += 1
                return n
            }
            return nextPage(parent)
        }
        val e = p(n).extra ?: Extra().also { it.numberOfUse = 1; p(n).extra = it }
        val areas = n.children("pageArea")
        val sets = n.children("pageSet")
        if (option(n.attr("relation"), "orderedOccurrence", "duplexPaginated", "simplexPaginated") == "orderedOccurrence") {
            if (e.pageIndex + 1 < areas.size) { e.pageIndex += 1; return nextPage(areas[e.pageIndex]) }
            if (e.pageSetIndex + 1 < sets.size) { e.pageSetIndex += 1; return nextPage(sets[e.pageSetIndex]) }
            if (isUsablePage(n)) { e.numberOfUse += 1; e.pageIndex = -1; e.pageSetIndex = -1; return nextPage(n) }
            val parent = n.parent!!
            if (parent.name == "pageSet") return nextPage(parent)
            cleanPage(n)
            return nextPage(n)
        }
        val parity = if (pageNumber % 2 == 0) "even" else "odd"
        val position = if (pageNumber == 0) "first" else "rest"
        fun oddOrEven(a: XfaNode) = option(a.attr("oddOrEven"), "any", "even", "odd")
        fun pagePosition(a: XfaNode) = option(a.attr("pagePosition"), "any", "first", "last", "only", "rest")
        return areas.firstOrNull { oddOrEven(it) == parity && pagePosition(it) == position }
            ?: areas.firstOrNull { oddOrEven(it) == "any" && pagePosition(it) == position }
            ?: areas.firstOrNull { oddOrEven(it) == "any" && pagePosition(it) == "any" }
            ?: areas[0]
    }

    private fun pageAreaHtml(n: XfaNode): H {
        val e = p(n).extra ?: Extra().also { it.numberOfUse = 1; p(n).extra = it }
        e.children = ArrayList()
        val page = H("div")
        page.cls.add("xfaPage")
        page.attrs.node = n
        page.attrs.xfaName = n.attr("name").orEmpty()
        val medium = child(n, "medium")
        val short = medium?.let { measurement(it.attr("short"), "0") } ?: 0.0
        val long = medium?.let { measurement(it.attr("long"), "0") } ?: 0.0
        if (short != 0.0 && long != 0.0) {
            val landscape = option(medium!!.attr("orientation"), "portrait", "landscape") == "landscape"
            page.style["width"] = measureToString(if (landscape) long else short)
            page.style["height"] = measureToString(if (landscape) short else long)
            e.space = if (landscape) Space(long, short) else Space(short, long)
        } else {
            warnings.add("XFA - No medium specified in pageArea: please file a bug.")
        }
        childrenToHTML(n, setOf("area", "draw", "field", "subform"))
        e.gen = null
        for (ca in n.children("contentArea")) {
            val cp = p(ca)
            val div = H("div")
            div.cls.add("xfaContentarea")
            div.attrs.node = ca
            div.style["left"] = measureToString(cp.x)
            div.style["top"] = measureToString(cp.y)
            div.style["width"] = measureToString(cp.w)
            div.style["height"] = measureToString(cp.h)
            e.children.add(div)
        }
        page.children.addAll(e.children)
        return page
    }

    private fun toHTML(n: XfaNode, space: Space): Res = when {
        n.ns != XfaNs.TEMPLATE -> Res.EMPTY
        n.name == "subform" || n.name == "exclGroup" -> containerHtml(n, space)
        n.name == "field" -> fieldHtml(n, space)
        n.name == "draw" -> drawHtml(n, space)
        n.name == "area" -> areaHtml(n, space)
        else -> Res.EMPTY
    }

    private fun childrenToHTML(n: XfaNode, filter: Set<String>): Res {
        val e = p(n).extra!!
        if (e.gen == null) {
            e.gen = 0
            e.genList = contained(n).filter { it.ns == XfaNs.TEMPLATE && it.name in filter }
        } else {
            val res = toHTML(e.failingNode!!, availableSpace(n))
            if (!res.success) return res
            res.html?.let { addHTML(n, it, res.bbox) }
            e.failingNode = null
        }
        while (e.gen!! < e.genList.size) {
            val node = e.genList[e.gen!!]
            e.gen = e.gen!! + 1
            val res = toHTML(node, availableSpace(n))
            if (!res.success) {
                e.failingNode = node
                return res
            }
            res.html?.let { addHTML(n, it, res.bbox) }
        }
        e.gen = null
        return Res.EMPTY
    }

    private fun createLine(n: XfaNode, children: MutableList<H> = ArrayList()) = H("div", Attrs().also { it.cls.add(if (p(n).layout == "lr-tb") "xfaLr" else "xfaRl") }, children)

    private fun flushHTML(n: XfaNode): H? {
        if (n.name != "subform" && n.name != "exclGroup") return null
        val e = p(n).extra ?: return null
        val html = H("div", e.attrs, e.children)
        e.failingNode?.let { f ->
            flushHTML(f)?.let { if (p(n).layout!!.endsWith("-tb")) html.children.add(createLine(n, arrayListOf(it))) else html.children.add(it) }
        }
        return if (html.children.isEmpty()) null else html
    }

    private fun addHTML(n: XfaNode, html: H, bbox: DoubleArray?) {
        val e = p(n).extra!!
        val layout = p(n).layout
        if (layout == null) {
            if (n.name == "area" && bbox != null) {
                e.width = maxOf(e.width, bbox[0] + bbox[2])
                e.height = maxOf(e.height, bbox[1] + bbox[3])
            }
            e.children.add(html)
            return
        }
        val (x, y, w, h) = (bbox ?: doubleArrayOf(Double.NaN, Double.NaN, Double.NaN, Double.NaN)).let { listOf(it[0], it[1], it[2], it[3]) }
        when (layout) {
            "position" -> {
                e.width = maxOf(e.width, x + w)
                e.height = maxOf(e.height, y + h)
                e.children.add(html)
            }
            "lr-tb", "rl-tb" -> {
                if (e.line == null || e.attempt == 1) {
                    e.line = createLine(n).also { e.children.add(it) }
                    e.numberInLine = 0
                }
                e.numberInLine += 1
                e.line!!.children.add(html)
                if (e.attempt == 0) {
                    e.currentWidth += w
                    e.height = jsMax(e.height, e.prevHeight + h)
                } else {
                    e.currentWidth = w
                    e.prevHeight = e.height
                    e.height += h
                    e.attempt = 0
                }
                e.width = jsMax(e.width, e.currentWidth)
            }
            "rl-row", "row" -> {
                e.children.add(html)
                e.width += w
                e.height = jsMax(e.height, h)
                val height = measureToString(e.height)
                for (c in e.children) c.style["height"] = height
            }
            "table", "tb" -> {
                e.width = clamp(w, e.width, e.available.width)
                e.height += h
                e.children.add(html)
            }
        }
    }

    // Math.max and MathClamp with JS's NaN: any NaN argument gives NaN.
    private fun jsMax(a: Double, b: Double) = if (a.isNaN() || b.isNaN()) Double.NaN else maxOf(a, b)
    private fun clamp(v: Double, min: Double, max: Double) = if (v.isNaN() || min.isNaN() || max.isNaN()) Double.NaN else minOf(maxOf(v, min), max)

    private fun availableSpace(n: XfaNode): Space {
        val pr = p(n)
        val e = pr.extra!!
        if (pr.layout == null) return e.space ?: Space(0.0, 0.0)
        val m = margin(n)
        val marginV = m?.let { it.top + it.bottom } ?: 0.0
        val marginH = m?.let { it.left + it.right } ?: 0.0
        val a = e.available
        return when (pr.layout) {
            "lr-tb", "rl-tb" -> if (e.attempt == 0) Space(a.width - marginH - e.currentWidth, a.height - marginV - e.prevHeight)
                else Space(a.width - marginH, a.height - marginV - e.height)
            "rl-row", "row" -> Space(e.columnWidths!!.drop(e.currentColumn).sum(), a.height - marginH)
            "table", "tb" -> Space(a.width - marginH, a.height - marginV - e.height)
            else -> a
        }
    }

    private fun transformedBBox(n: XfaNode): DoubleArray {
        val pr = p(n)
        var w = pr.w ?: Double.NaN
        var h = pr.h ?: Double.NaN
        val (cx, cy) = when (pr.anchorType) {
            "bottomCenter" -> w / 2 to h
            "bottomLeft" -> 0.0 to h
            "bottomRight" -> w to h
            "middleCenter" -> w / 2 to h / 2
            "middleLeft" -> 0.0 to h / 2
            "middleRight" -> w to h / 2
            "topCenter" -> w / 2 to 0.0
            "topRight" -> w to 0.0
            else -> 0.0 to 0.0
        }
        val x: Double
        val y: Double
        when (pr.rotate) {
            0 -> { x = -cx; y = -cy }
            90 -> { x = -cy; y = cx; val t = w; w = h; h = -t }
            180 -> { x = cx; y = cy; w = -w; h = -h }
            270 -> { x = cy; y = -cx; val t = w; w = -h; h = t }
            else -> { x = Double.NaN; y = Double.NaN }
        }
        return doubleArrayOf(pr.x + x + minOf(0.0, w), pr.y + y + minOf(0.0, h), Math.abs(w), Math.abs(h))
    }

    private fun isSplittable(n: XfaNode): Boolean = when (n.name) {
        "template" -> true
        "subform", "exclGroup" -> {
            val parent = subformParent(n)
            val e = p(n).extra!!
            when {
                !isSplittable(parent) -> false
                e.splittable != null -> e.splittable!!
                p(n).layout == "position" || p(n).layout!!.contains("row") -> false.also { e.splittable = false }
                n.name == "subform" && child(n, "keep")?.let { option(it.attr("intact"), "none", "contentArea", "pageArea") != "none" } == true -> false.also { e.splittable = false }
                p(parent).layout?.endsWith("-tb") == true && p(parent).extra!!.numberInLine != 0 -> false
                else -> true.also { e.splittable = true }
            }
        }
        else -> false
    }

    private fun isThereMoreWidth(n: XfaNode): Boolean {
        if (n.name != "subform" && n.name != "exclGroup") return false
        val e = p(n).extra
        return (p(n).layout!!.endsWith("-tb") && e!!.attempt == 0 && e.numberInLine > 0) || isThereMoreWidth(n.parent!!)
    }

    private fun setFirstUnsplittable(n: XfaNode) {
        if (firstUnsplittable == null) { firstUnsplittable = n; noLayoutFailure = true }
    }

    private fun unsetFirstUnsplittable(n: XfaNode) {
        if (firstUnsplittable === n) noLayoutFailure = false
    }

    private fun checkDimensions(n: XfaNode, space: Space): Boolean {
        if (firstUnsplittable == null) return true
        val pr = p(n)
        if (pr.w == 0.0 || pr.h == 0.0) return true
        val parent = subformParent(n)
        val pp = p(parent)
        val attempt = pp.extra?.attempt ?: 0
        val (_, y, w, h) = transformedBBox(n).toList()
        fun round(v: Double) = Math.round(v).toDouble()
        when (pp.layout) {
            "lr-tb", "rl-tb" -> {
                if (attempt == 0) {
                    if (!noLayoutFailure) {
                        if (pr.h != null && round(h - space.height) > ERROR) return false
                        if (pr.w != null) {
                            if (round(w - space.width) <= ERROR) return true
                            if (pp.extra!!.numberInLine == 0) return space.height > ERROR
                            return false
                        }
                        return space.width > ERROR
                    }
                    if (pr.w != null) return round(w - space.width) <= ERROR
                    return space.width > ERROR
                }
                if (noLayoutFailure) return true
                if (pr.h != null && round(h - space.height) > ERROR) return false
                if (pr.w == null || round(w - space.width) <= ERROR) return space.height > ERROR
                if (isThereMoreWidth(parent)) return false
                return space.height > ERROR
            }
            "table", "tb" -> {
                if (noLayoutFailure) return true
                if (pr.h != null && !isSplittable(n)) return round(h - space.height) <= ERROR
                if (pr.w == null || round(w - space.width) <= ERROR) return space.height > ERROR
                if (isThereMoreWidth(parent)) return false
                return space.height > ERROR
            }
            "position" -> {
                if (noLayoutFailure) return true
                if (pr.h == null || round(h + y - space.height) <= ERROR) return true
                return h + y > (p(currentContentArea!!).h ?: Double.NaN)
            }
            "rl-row", "row" -> {
                if (noLayoutFailure) return true
                if (pr.h != null) return round(h - space.height) <= ERROR
                return true
            }
            else -> return true
        }
    }

    private fun fixDimensions(n: XfaNode) {
        val parent = subformParent(n)
        val pp = p(parent)
        val pr = p(n)
        if (pp.layout?.contains("row") == true) {
            val e = pp.extra!!
            val cw = e.columnWidths!!
            val width = if (pr.colSpan == -1) cw.drop(e.currentColumn).sum() else cw.drop(e.currentColumn).take(pr.colSpan).sum()
            if (!width.isNaN()) pr.w = width
        }
        if (pp.layout != null && pp.layout != "position") { pr.x = 0.0; pr.y = 0.0 }
        if (pr.layout == "table" && pr.w == null) pr.w = pr.columnWidths.sum()
    }

    private fun dimensions(n: XfaNode, style: MutableMap<String, String>) {
        val parent = subformParent(n)
        val pp = p(parent)
        val pr = p(n)
        if (pp.layout?.contains("row") == true) {
            val e = pp.extra!!
            val cw = e.columnWidths!!
            val w: Double
            if (pr.colSpan == -1) {
                w = cw.drop(e.currentColumn).sum()
                e.currentColumn = 0
            } else {
                w = cw.drop(e.currentColumn).take(pr.colSpan).sum()
                e.currentColumn = (e.currentColumn + pr.colSpan) % cw.size
            }
            if (!w.isNaN()) pr.w = w
        }
        style["width"] = pr.w?.let { measureToString(it) } ?: "auto"
        style["height"] = pr.h?.let { measureToString(it) } ?: "auto"
    }

    private fun position(n: XfaNode, style: MutableMap<String, String>) {
        val layout = p(subformParent(n)).layout
        if (layout != null && layout != "position") return
        style["position"] = "absolute"
        style["left"] = measureToString(p(n).x)
        style["top"] = measureToString(p(n).y)
    }

    private fun anchorType(n: XfaNode, style: MutableMap<String, String>) {
        val layout = p(subformParent(n)).layout
        if (layout != null && layout != "position") return
        val t = when (p(n).anchorType) {
            "bottomCenter" -> "translate(-50%, -100%)"
            "bottomLeft" -> "translate(0,-100%)"
            "bottomRight" -> "translate(-100%,-100%)"
            "middleCenter" -> "translate(-50%,-50%)"
            "middleLeft" -> "translate(0,-50%)"
            "middleRight" -> "translate(-100%,-50%)"
            "topCenter" -> "translate(-50%,0)"
            "topRight" -> "translate(-100%,0)"
            else -> ""
        }
        style["transform"] = style["transform"].orEmpty() + t
    }

    private fun rotate(n: XfaNode, style: MutableMap<String, String>) {
        val r = p(n).rotate
        if (r == 0) return
        style["transform"] = style["transform"].orEmpty() + "rotate(-${r}deg)"
        style["transformOrigin"] = "top left"
    }

    private fun presence(n: XfaNode, style: MutableMap<String, String>) {
        when (p(n).presence) {
            "invisible" -> style["visibility"] = "hidden"
            "hidden", "inactive" -> style["display"] = "none"
        }
    }

    private fun hAlign(n: XfaNode, style: MutableMap<String, String>) {
        when (p(n).hAlign) {
            "left" -> style["alignSelf"] = "start"
            "center" -> style["alignSelf"] = "center"
            "right" -> style["alignSelf"] = "end"
        }
    }

    private fun marginTo(n: XfaNode, style: MutableMap<String, String>) {
        margin(n)?.let { style["margin"] = marginStyle(it) }
    }

    private fun setMinMax(n: XfaNode, style: MutableMap<String, String>) {
        if (p(subformParent(n)).layout != "position") return
        val pr = p(n)
        if (pr.minW > 0) style["minWidth"] = measureToString(pr.minW)
        if (pr.maxW > 0) style["maxWidth"] = measureToString(pr.maxW)
        if (pr.minH > 0) style["minHeight"] = measureToString(pr.minH)
        if (pr.maxH > 0) style["maxHeight"] = measureToString(pr.maxH)
    }

    private class BorderExtra(val widths: List<Double>, val insets: List<Double>)

    private fun borderExtra(border: XfaNode): BorderExtra {
        val edges = border.children("edge").take(4).map { measurement(it.attr("thickness"), "0.5pt") }.toMutableList()
        while (edges.size < 4) edges.add(edges.lastOrNull() ?: 0.5)
        val m = margin(border)
        return BorderExtra(edges, if (m == null) listOf(0.0, 0.0, 0.0, 0.0) else listOf(m.top, m.right, m.bottom, m.left))
    }

    private fun borderDims(owner: XfaNode?): Dims {
        val b = owner?.let { child(it, "border") } ?: return Dims(0.0, 0.0)
        val e = borderExtra(b)
        return Dims(e.widths[0] + e.widths[2] + e.insets[0] + e.insets[2], e.widths[1] + e.widths[3] + e.insets[1] + e.insets[3])
    }

    /** Border.$toStyle, for the keys that place things: its margin, and the border keys createWrapper moves. */
    private fun borderStyle(border: XfaNode): Map<String, String> {
        val style = LinkedHashMap<String, String>()
        margin(border)?.let { style["margin"] = marginStyle(it) }
        val widths = borderExtra(border).widths
        style["borderStyle"] = "solid"
        style["borderWidth"] = widths.joinToString(" ") { measureToString(it) }
        style["borderColor"] = "#000000"
        return style
    }

    private fun createWrapper(n: XfaNode, html: H): H {
        val style = html.style
        val wrapper = H("div")
        wrapper.cls.add("xfaWrapper")
        html.cls.add("xfaWrapped")
        val border = child(n, "border")
        if (border != null) {
            val e = borderExtra(border)
            val widths = e.widths
            val insets = e.insets
            var top = insets[0]
            var left = insets[3]
            val insetsH = insets[0] + insets[2]
            val insetsW = insets[1] + insets[3]
            val width: String
            val height: String
            when (option(border.attr("hand"), "even", "left", "right")) {
                "even" -> {
                    top -= widths[0] / 2
                    left -= widths[3] / 2
                    width = "calc(100% + ${JsNum((widths[1] + widths[3]) / 2 - insetsW)}px)"
                    height = "calc(100% + ${JsNum((widths[0] + widths[2]) / 2 - insetsH)}px)"
                }
                "left" -> {
                    top -= widths[0]
                    left -= widths[3]
                    width = "calc(100% + ${JsNum(widths[1] + widths[3] - insetsW)}px)"
                    height = "calc(100% + ${JsNum(widths[0] + widths[2] - insetsH)}px)"
                }
                else -> {
                    width = if (insetsW != 0.0) "calc(100% - ${JsNum(insetsW)}px)" else "100%"
                    height = if (insetsH != 0.0) "calc(100% - ${JsNum(insetsH)}px)" else "100%"
                }
            }
            val b = H("div")
            b.cls.add("xfaBorder")
            b.style["top"] = "${JsNum(top)}px"
            b.style["left"] = "${JsNum(left)}px"
            b.style["width"] = width
            b.style["height"] = height
            for (k in listOf("border", "borderWidth", "borderColor", "borderRadius", "borderStyle")) style.remove(k)?.let { b.style[k] = it }
            wrapper.children.add(b)
            wrapper.children.add(html)
        } else {
            wrapper.children.add(html)
        }
        for (k in listOf("background", "backgroundClip", "top", "left", "width", "height", "minWidth", "minHeight", "maxWidth", "maxHeight", "transform", "transformOrigin", "visibility")) {
            style.remove(k)?.let { wrapper.style[k] = it }
        }
        wrapper.style["position"] = if (style["position"] == "absolute") "absolute" else "relative"
        style.remove("position")
        style.remove("alignSelf")?.let { wrapper.style["alignSelf"] = it }
        return wrapper
    }

    private fun JsNum(v: Double) = com.pagepatch.core.pdf.JsNumber.toJsString(v)

    private fun containerHtml(n: XfaNode, space: Space): Res {
        val pr = p(n)
        val isSubform = n.name == "subform"
        val flow = if (isSubform) flow(n) else null
        if (pr.presence == "hidden" || pr.presence == "inactive") return Res.EMPTY
        if (!isSubform && (pr.h == 0.0 || pr.w == 0.0)) return Res.EMPTY
        flow?.breakBefore?.let { if (handleBreak(it)) return Res(false, null, null, it) }
        if (pr.extra?.afterBreakAfter == true) return Res.EMPTY
        fixDimensions(n)
        val attrs = Attrs()
        attrs.node = n
        val e = pr.extra ?: Extra().also { pr.extra = it }
        e.children = ArrayList()
        e.line = null
        e.attrs = attrs
        e.attempt = 0
        e.numberInLine = 0
        e.available = Space(minOf(pr.w.takeUnless { it == 0.0 } ?: Double.POSITIVE_INFINITY, space.width), minOf(pr.h.takeUnless { it == 0.0 } ?: Double.POSITIVE_INFINITY, space.height))
        e.width = 0.0
        e.height = 0.0
        e.prevHeight = 0.0
        e.currentWidth = 0.0
        val saved = noLayoutFailure
        val splittable = isSplittable(n)
        if (!splittable) setFirstUnsplittable(n)
        if (!checkDimensions(n, space)) return Res.FAILURE
        val filter = if (isSubform) setOf("area", "draw", "exclGroup", "field", "subform", "subformSet") else setOf("field")
        if (pr.layout!!.contains("row")) {
            val cw = p(subformParent(n)).columnWidths
            if (cw.isNotEmpty()) { e.columnWidths = cw; e.currentColumn = 0 }
        }
        val style = LinkedHashMap<String, String>()
        anchorType(n, style)
        dimensions(n, style)
        position(n, style)
        presence(n, style)
        child(n, "border")?.let { style.putAll(borderStyle(it)) }
        marginTo(n, style)
        hAlign(n, style)
        attrs.style = style
        attrs.cls.add(if (isSubform) "xfaSubform" else "xfaExclgroup")
        attrs.cls.add(layoutClass(pr.layout))
        if (!n.attr("name").isNullOrEmpty()) attrs.xfaName = n.attr("name")
        flow?.overflow?.let { o ->
            if (o.addLeader) { o.addLeader = false; o.leader?.let { handleOverflow(n, it, space) } }
        }
        pushPara(n)
        val isLrTb = pr.layout == "lr-tb" || pr.layout == "rl-tb"
        val maxRun = if (isLrTb) MAX_ATTEMPTS_FOR_LRTB_LAYOUT else 1
        while (e.attempt < maxRun) {
            if (isLrTb && e.attempt == MAX_ATTEMPTS_FOR_LRTB_LAYOUT - 1) e.numberInLine = 0
            val result = childrenToHTML(n, filter)
            if (result.success) break
            if (result.isBreak) { popPara(n); return result }
            if (isLrTb && e.attempt == 0 && e.numberInLine == 0 && !noLayoutFailure) { e.attempt = maxRun; break }
            e.attempt++
        }
        popPara(n)
        if (!splittable) unsetFirstUnsplittable(n)
        if (isSubform) noLayoutFailure = saved
        if (e.attempt == maxRun) {
            flow?.overflow?.let { overflowNode = it }
            if (!splittable) pr.extra = null
            return Res.FAILURE
        }
        flow?.overflow?.let { o ->
            if (o.addTrailer) { o.addTrailer = false; o.trailer?.let { handleOverflow(n, it, space) } }
        }
        val m = margin(n)
        val marginH = m?.let { it.left + it.right } ?: 0.0
        val marginV = m?.let { it.top + it.bottom } ?: 0.0
        val width = jsMax(e.width + marginH, pr.w ?: 0.0)
        val height = jsMax(e.height + marginV, pr.h ?: 0.0)
        val bbox = doubleArrayOf(pr.x, pr.y, width, height)
        if (pr.w == null) style["width"] = measureToString(width)
        if (pr.h == null) style["height"] = measureToString(height)
        if (isSubform && (style["width"] == "0px" || style["height"] == "0px") && e.children.isEmpty()) return Res.EMPTY
        val html = H("div", attrs, e.children)
        val result = Res(true, createWrapper(n, html), bbox)
        flow?.breakAfter?.let {
            if (handleBreak(it)) { e.afterBreakAfter = true; return Res(false, null, null, it) }
        }
        pr.extra = null
        return result
    }

    private fun areaHtml(n: XfaNode, space: Space): Res {
        val pr = p(n)
        val attrs = Attrs()
        attrs.node = n
        attrs.cls.add("xfaArea")
        if (!n.attr("name").isNullOrEmpty()) attrs.xfaName = n.attr("name")
        val style = LinkedHashMap<String, String>()
        position(n, style)
        attrs.style = style
        val e = Extra()
        e.attrs = attrs
        e.space = space
        pr.extra = e
        val result = childrenToHTML(n, setOf("area", "draw", "field", "exclGroup", "subform", "subformSet"))
        if (!result.success) {
            if (result.isBreak) return result
            pr.extra = null
            return Res.FAILURE
        }
        style["width"] = measureToString(e.width)
        style["height"] = measureToString(e.height)
        val bbox = doubleArrayOf(pr.x, pr.y, e.width, e.height)
        pr.extra = null
        return Res(true, H("div", attrs, e.children), bbox)
    }

    private fun layoutClass(layout: String?) = when (layout) {
        "lr-tb" -> "xfaLrTb"
        "rl-row" -> "xfaRlRow"
        "rl-tb" -> "xfaRlTb"
        "row" -> "xfaRow"
        "table" -> "xfaTable"
        "tb" -> "xfaTb"
        else -> "xfaPosition"
    }

    /** html_utils.js layoutNode: the size of a node's text value laid out in its width. */
    private fun layoutNode(n: XfaNode, space: Space): TextLayout {
        val pr = p(n)
        val value = child(n, "value")
        if ((pr.w != null && pr.w != 0.0 && pr.h != null && pr.h != 0.0) || value == null) return TextLayout(null, null, false)
        val m = margin(n)
        val marginH = m?.let { it.left + it.right } ?: 0.0
        val marginV = m?.let { it.top + it.bottom } ?: 0.0
        var lineHeight: Double? = null
        var paraMargin: ParaMargin? = null
        child(n, "para")?.let { para ->
            fun opt(a: String) = para.attr(a).takeUnless { it.isNullOrEmpty() }?.let { measurement(it, "0pt") }
            lineHeight = opt("lineHeight")
            paraMargin = ParaMargin(opt("spaceAbove") ?: 0.0, opt("spaceBelow") ?: 0.0, opt("marginLeft") ?: 0.0, opt("marginRight") ?: 0.0)
        }
        var font = child(n, "font")
        if (font == null) {
            var parent = n.parent
            while (parent != null && parent !== template) {
                child(parent, "font")?.let { font = it }
                if (font != null) break
                parent = parent.parent
            }
        }
        val maxWidth = (pr.w.takeUnless { it == 0.0 } ?: space.width) - marginH
        val measure = TextMeasure(font?.let { fontSpec(it) }, paraMargin, lineHeight, fonts)
        val exData = child(value, "exData")
        val body = exData?.takeIf { it.attr("contentType") == "text/html" }?.children?.firstOrNull { it.ns == XfaNs.XHTML }
        val res = if (body != null) {
            pushGlyphs(body, measure)
            measure.compute(maxWidth)
        } else {
            val text = valueText(value)
            if (text.isNullOrEmpty()) null else { measure.addString(text); measure.compute(maxWidth) }
        }
        var width = res?.width
        var height = res?.height
        if (width != null && (pr.w == null || pr.w == 0.0)) width += marginH
        if (height != null && (pr.h == null || pr.h == 0.0)) height += marginV
        return TextLayout(width, height, res?.isBroken ?: false)
    }

    private fun computeBbox(n: XfaNode, html: H, space: Space?): DoubleArray? {
        val pr = p(n)
        if (pr.w != null && pr.h != null) return doubleArrayOf(pr.x, pr.y, pr.w!!, pr.h!!)
        space ?: return null
        val parent = subformParent(n)
        val width = pr.w ?: run {
            val w = if (pr.maxW == 0.0) (if (p(parent).layout == "position" && p(parent).w != null) 0.0 else pr.minW) else minOf(pr.maxW, space.width)
            html.style["width"] = measureToString(w)
            w
        }
        val height = pr.h ?: run {
            val h = if (pr.maxH == 0.0) (if (p(parent).layout == "position" && p(parent).h != null) 0.0 else pr.minH) else minOf(pr.maxH, space.height)
            html.style["height"] = measureToString(h)
            h
        }
        return doubleArrayOf(pr.x, pr.y, width, height)
    }

    /** The HTML of a value: rich text for texts and numbers, an svg for a line or rectangle, an image; null when empty. */
    private fun valueHtml(value: XfaNode?): H? {
        value ?: return null
        val content = value.children.firstOrNull { it.ns == XfaNs.TEMPLATE && it.name in VALUE_KINDS } ?: return null
        return when (content.name) {
            "exData" -> if (content.attr("contentType") == "text/html" && content.children.any { it.ns == XfaNs.XHTML }) H("div").also { it.cls.add("xfaRich") } else null
            // Line, Rectangle and Arc.$toHTML: the svg fills its draw (width and height 100%, by style or attribute).
            "line", "rectangle", "arc" -> H("svg").also { it.style["width"] = "100%"; it.style["height"] = "100%" }
            "image" -> if (content.text().isBlank()) null else H("img").also { it.cls.add("xfaImage") }
            else -> H("div").also { it.cls.add("xfaRich"); it.children.add(H("span")) }
        }
    }

    private fun setPara(n: XfaNode, nodeStyle: MutableMap<String, String>?, value: H) {
        if ("xfaRich" !in value.cls) return
        if (nodeStyle != null) {
            if (p(n).h == null) nodeStyle["height"] = "auto"
            if (p(n).w == null) nodeStyle["width"] = "auto"
        }
        val para = paraStack.lastOrNull() ?: return
        value.style["display"] = "flex"
        value.style["flexDirection"] = "column"
        when (option(para.attr("vAlign"), "top", "bottom", "middle")) {
            "top" -> value.style["justifyContent"] = "start"
            "bottom" -> value.style["justifyContent"] = "end"
            "middle" -> value.style["justifyContent"] = "center"
        }
        fun opt(a: String) = para.attr(a).takeUnless { it.isNullOrEmpty() }?.let { measurement(it, "0pt") }
        opt("marginLeft")?.let { value.style.putIfAbsent("paddingLeft", measureToString(it)) }
        opt("marginRight")?.let { value.style.putIfAbsent("paddingRight", measureToString(it)) }
        opt("spaceAbove")?.let { value.style.putIfAbsent("paddingTop", measureToString(it)) }
        opt("spaceBelow")?.let { value.style.putIfAbsent("paddingBottom", measureToString(it)) }
    }

    private fun drawHtml(n: XfaNode, space: Space): Res {
        val pr = p(n)
        if (pr.presence == "hidden" || pr.presence == "inactive") return Res.EMPTY
        fixDimensions(n)
        pushPara(n)
        val savedW = pr.w
        val savedH = pr.h
        val t = layoutNode(n, space)
        if (t.w != null && t.w != 0.0 && !t.w.isNaN() && pr.w == null) {
            if (t.isBroken && isThereMoreWidth(subformParent(n))) { popPara(n); return Res.FAILURE }
            pr.w = t.w
        }
        if (t.h != null && t.h != 0.0 && !t.h.isNaN() && pr.h == null) pr.h = t.h
        setFirstUnsplittable(n)
        if (!checkDimensions(n, space)) {
            pr.w = savedW
            pr.h = savedH
            popPara(n)
            return Res.FAILURE
        }
        unsetFirstUnsplittable(n)
        val style = LinkedHashMap<String, String>()
        hAlign(n, style)
        dimensions(n, style)
        position(n, style)
        presence(n, style)
        rotate(n, style)
        anchorType(n, style)
        child(n, "border")?.let { style.putAll(borderStyle(it)) }
        marginTo(n, style)
        setMinMax(n, style)
        style.remove("margin")?.let { style["padding"] = it }
        val html = H("div")
        html.cls.add("xfaDraw")
        if (child(n, "font") != null) html.cls.add("xfaFont")
        html.attrs.node = n
        html.attrs.style = style
        if (!n.attr("name").isNullOrEmpty()) html.attrs.xfaName = n.attr("name")
        val bbox = computeBbox(n, html, space)
        val value = valueHtml(child(n, "value"))
        if (value != null) {
            html.children.add(value)
            setPara(n, style, value)
        }
        pr.w = savedW
        pr.h = savedH
        popPara(n)
        return Res(true, createWrapper(n, html), bbox)
    }

    /** The field's widget; without a ui, one is added as pdf.js adds it, from the number of items lists. */
    private fun ensureUi(n: XfaNode): XfaNode? {
        child(n, "ui")?.let { ui -> return ui.children.firstOrNull { it.ns == XfaNs.TEMPLATE && it.name in UI_WIDGETS } }
        val ui = XfaNode(XfaNs.TEMPLATE, "ui").also { n.append(it) }
        val kind = when (n.children("items").size) { 0 -> "textEdit"; 1 -> "checkButton"; else -> "choiceList" }
        return XfaNode(XfaNs.TEMPLATE, kind).also { ui.append(it) }
    }

    private fun captionHtml(caption: XfaNode, space: Space): H? {
        val value = valueHtml(child(caption, "value")) ?: return null
        pushPara(caption)
        val placement = option(caption.attr("placement"), "left", "bottom", "inline", "right", "top")
        var reserve = Math.ceil(measurement(caption.attr("reserve")))
        if (reserve <= 0) {
            val t = captionExtra(caption, space)
            reserve = (if (placement == "top" || placement == "bottom") t.h else t.w) ?: Double.NaN
        }
        val style = LinkedHashMap<String, String>()
        marginTo(caption, style)
        when (placement) {
            "left", "right" -> if (reserve > 0) style["width"] = measureToString(reserve)
            "top", "bottom" -> if (reserve > 0) style["height"] = measureToString(reserve)
        }
        setPara(caption, null, value)
        popPara(caption)
        return H("div", Attrs().also { it.cls.add("xfaCaption"); it.style = style }, arrayListOf(value))
    }

    private fun captionExtra(caption: XfaNode, space: Space): TextLayout {
        val pr = p(caption)
        pr.captionExtra?.let { return it }
        val reserve = Math.ceil(measurement(caption.attr("reserve")))
        val s = when (option(caption.attr("placement"), "left", "bottom", "inline", "right", "top")) {
            "left", "right", "inline" -> Space(if (reserve <= 0) space.width else reserve, space.height)
            else -> Space(space.width, if (reserve <= 0) space.height else reserve)
        }
        return layoutNode(caption, s).also { pr.captionExtra = it }
    }

    private fun widgetHtml(field: XfaNode, widget: XfaNode): H? {
        val label = H("label")
        label.cls.add("xfaLabel")
        val style = LinkedHashMap<String, String>()
        when (widget.name) {
            "textEdit", "numericEdit", "dateTimeEdit", "passwordEdit" -> {
                child(widget, "border")?.let { style.putAll(borderStyle(it)) }
                marginTo(widget, style)
                val multiLine = widget.attr("multiLine")?.trim()?.toIntOrNull()?.takeIf { it == 0 || it == 1 }
                val input = H(if (widget.name == "textEdit" && multiLine == 1) "textarea" else "input", Attrs().also { it.cls.add("xfaTextfield"); it.style = style })
                label.children.add(input)
            }
            "checkButton" -> {
                marginTo(widget, style)
                val size = measureToString(measurement(widget.attr("size"), "10pt"))
                style["width"] = size
                style["height"] = size
                val radio = subformParent(field).name == "exclGroup"
                label.children.add(H("input", Attrs().also { it.cls.add(if (radio) "xfaRadio" else "xfaCheckbox"); it.style = style }))
            }
            "choiceList" -> {
                child(widget, "border")?.let { style.putAll(borderStyle(it)) }
                marginTo(widget, style)
                label.children.add(H("select", Attrs().also { it.cls.add("xfaSelect"); it.style = style }))
            }
            "button" -> return H("button", Attrs().also { it.cls.add("xfaButton") })
            // ImageEdit.$toHTML: an empty div for an embedded image, which then gets the value's image; nothing for a
            // linked one. A signature has no HTML.
            "imageEdit" -> return if (widget.attr("data") == "embed") H("div") else null
            "signature" -> return null
            else -> { warnings.add("XFA layout - ${widget.name} is not supported yet"); return null }
        }
        return label
    }

    private fun fieldHtml(n: XfaNode, space: Space): Res {
        val pr = p(n)
        val widget = ensureUi(n)
        if (pr.presence == "hidden" || pr.presence == "inactive" || pr.h == 0.0 || pr.w == 0.0) return Res.EMPTY
        val captionNode = child(n, "caption")
        captionNode?.let { p(it).captionExtra = null }
        pushPara(n)
        val caption = captionNode?.let { captionHtml(it, space) }
        val savedW = pr.w
        val savedH = pr.h
        val m = margin(n)
        val marginH = m?.let { it.left + it.right } ?: 0.0
        val marginV = m?.let { it.top + it.bottom } ?: 0.0
        var dims: Dims? = null
        if (pr.w == null || pr.h == null) {
            var uiW: Double
            var uiH: Double
            if (widget?.name == "checkButton") {
                uiW = measurement(widget.attr("size"), "10pt")
                uiH = uiW
            } else {
                val t = layoutNode(n, space)
                if (t.w != null) { uiW = t.w; uiH = t.h ?: 0.0 } else { uiW = 0.0; uiH = metrics(child(n, "font"), fonts, real = true).lineNoGap }
            }
            dims = borderDims(widget)
            uiW += dims.w
            uiH += dims.h
            var width: Double
            var height: Double
            if (captionNode != null) {
                val c = captionExtra(captionNode, space)
                if (c.isBroken && isThereMoreWidth(subformParent(n))) { popPara(n); return Res.FAILURE }
                width = c.w ?: 0.0
                height = c.h ?: 0.0
                when (option(captionNode.attr("placement"), "left", "bottom", "inline", "right", "top")) {
                    "left", "right", "inline" -> width += uiW
                    else -> height += uiH
                }
            } else {
                width = uiW
                height = uiH
            }
            if (width != 0.0 && !width.isNaN() && pr.w == null) {
                width += marginH
                pr.w = minOf(if (pr.maxW <= 0) Double.POSITIVE_INFINITY else pr.maxW, if (pr.minW + 1 < width) width else pr.minW)
            }
            if (height != 0.0 && !height.isNaN() && pr.h == null) {
                height += marginV
                pr.h = minOf(if (pr.maxH <= 0) Double.POSITIVE_INFINITY else pr.maxH, if (pr.minH + 1 < height) height else pr.minH)
            }
        }
        popPara(n)
        fixDimensions(n)
        setFirstUnsplittable(n)
        if (!checkDimensions(n, space)) {
            pr.w = savedW
            pr.h = savedH
            popPara(n)
            return Res.FAILURE
        }
        unsetFirstUnsplittable(n)
        val style = LinkedHashMap<String, String>()
        dimensions(n, style)
        position(n, style)
        rotate(n, style)
        anchorType(n, style)
        presence(n, style)
        marginTo(n, style)
        hAlign(n, style)
        setMinMax(n, style)
        val html = H("div")
        html.cls.add("xfaField")
        if (child(n, "font") != null) html.cls.add("xfaFont")
        html.attrs.node = n
        html.attrs.style = style
        style.remove("margin")?.let { style["padding"] = it }
        if (!n.attr("name").isNullOrEmpty()) html.attrs.xfaName = n.attr("name")
        val border = child(n, "border")?.let { borderStyle(it) }
        val bbox = computeBbox(n, html, space)
        val ui = widget?.let { widgetHtml(n, it) }
        if (ui == null) {
            border?.let { style.putAll(it) }
            return Res(true, createWrapper(n, html), bbox)
        }
        val isButton = widget!!.name == "button"
        if (isButton) border?.let { ui.style.putAll(it) } else border?.let { style.putAll(it) }
        html.children.add(ui)
        if (widget.name == "imageEdit") valueHtml(child(n, "value"))?.let { ui.children.add(it) }
        val input = ui.children.firstOrNull()
        val h = pr.h
        if (widget.name != "imageEdit" && input != null && h != null && h != 0.0) {
            val bd = dims ?: borderDims(widget)
            val placement = captionNode?.let { option(it.attr("placement"), "left", "bottom", "inline", "right", "top") }
            if (captionNode != null && (placement == "top" || placement == "bottom")) {
                var captionHeight = Math.ceil(measurement(captionNode.attr("reserve")))
                if (captionHeight <= 0) captionHeight = captionExtra(captionNode, space).h ?: Double.NaN
                input.style["height"] = measureToString(h - captionHeight - marginV - bd.h)
            } else {
                input.style["height"] = "100%"
            }
        }
        if (caption == null) {
            ui.cls.add("xfaLeft")
            pr.w = savedW
            pr.h = savedH
            return Res(true, createWrapper(n, html), bbox)
        }
        if (isButton) {
            style.remove("padding")
            if (caption.name == "div") caption.name = "span"
            ui.children.add(caption)
            return Res(true, html, bbox)
        }
        if (widget.name == "checkButton") caption.cls[0] = "xfaCaptionForCheckButton"
        ui.children.add(0, caption)
        ui.cls.add(when (option(captionNode.attr("placement"), "left", "bottom", "inline", "right", "top")) {
            "right" -> "xfaRight"
            "top" -> "xfaTop"
            "bottom" -> "xfaBottom"
            else -> "xfaLeft"
        })
        pr.w = savedW
        pr.h = savedH
        return Res(true, createWrapper(n, html), bbox)
    }
}

private val VALUE_KINDS = setOf("arc", "boolean", "date", "dateTime", "decimal", "exData", "float", "image", "integer", "line", "rectangle", "text", "time")
private val UI_WIDGETS = setOf("barcode", "button", "checkButton", "choiceList", "dateTimeEdit", "defaultUi", "imageEdit", "numericEdit", "passwordEdit", "signature", "textEdit")
