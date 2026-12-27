package com.pagepatch.core.xfa

import com.pagepatch.core.edit.ImageDecoder
import com.pagepatch.core.edit.num
import com.pagepatch.core.forms.Images
import com.pagepatch.core.forms.SignatureImage
import com.pagepatch.core.forms.pdfText
import com.pagepatch.core.loadPdf
import com.pagepatch.core.pdf.ObjectCopier
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfContentStream
import com.pagepatch.core.pdf.PdfContext
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.saveClassic
import java.util.IdentityHashMap

/**
 * The in-memory form of a dynamic XFA document (see [xfaFormView]) and the fields that fail their validate scripts.
 */
class XfaView(val bytes: ByteArray, val invalid: List<XfaInvalid>, val warnings: List<String>)

/**
 * The in-memory form of a dynamic XFA document: its template laid out from its data (see [layoutXfa]) after its
 * FormCalc scripts ran (see [runXfaScripts]; the initialize events only when [initialize]), as static pages, with the
 * draws, captions and borders in the page content and an AcroForm field per fillable XFA field, named as [acroName]
 * names it and drawn with its current value. A calculated field is read-only, and a field that fails its validate
 * script gets a red frame. Null when the document isn't dynamic XFA. It is built again from the saved bytes after
 * each fill, so a value that changes the layout lays the form out again. Buttons are drawn and do nothing, and a
 * signature field is a box. Not drawn: barcode fields.
 */
fun xfaFormView(bytes: ByteArray, decoder: ImageDecoder? = null, initialize: Boolean = true): XfaView? {
    val src = loadPdf(bytes).doc
    if (!com.pagepatch.core.forms.readFields(src).xfaOnly) return null
    val form = loadXfaForm(src) ?: return null
    val names = xfaFieldNames(form)
    val run = runXfaScripts(form, emptyMap(), initialize) { names[it] }
    val finder = xfaFonts(src)
    val layout = layoutXfa(form, finder)
    val invalid = run.invalid.map { it.name }.toSet()
    val painter = XfaPainter(src, finder, invalid, calculatedFields(form), form.locales)
    val bytes = painter.paint(layout, decoder)
    return XfaView(bytes, run.invalid, run.warnings + form.locales.missing.map { "The form has no locale $it; en_US is used" })
}

fun xfaFormPdf(bytes: ByteArray, decoder: ImageDecoder? = null): ByteArray? = xfaFormView(bytes, decoder)?.bytes

private class XfaPainter(private val src: PdfDocument, private val finder: XfaFontFinder, private val invalid: Set<String>, private val calculated: Set<XfaNode>, private val locales: XfaLocales) {
    private val out = com.pagepatch.core.createPdfDocument()
    private val ctx: PdfContext = out.context
    private val fontKeys = IdentityHashMap<PdfDict, String>()
    // A turned field's rotation on the page (CSS's linear part, y down), from the transforms around it.
    private val turns = IdentityHashMap<XfaNode, DoubleArray>()
    private val fontsRef: PdfRef

    init {
        val srcFonts = ((src.catalog.lookup("AcroForm") as? PdfDict)?.lookup("DR") as? PdfDict)?.lookup("Font") as? PdfDict
        val copier = ObjectCopier(src.context, ctx)
        val fonts = PdfDict(ctx)
        if (srcFonts != null) for (key in srcFonts.keys()) {
            val d = srcFonts.lookup(key) as? PdfDict ?: continue
            fontKeys[d] = key.decodeText()
            fonts.set(key.decodeText(), copier.copy(srcFonts.get(key)!!))
        }
        fontsRef = ctx.register(fonts)
    }

    private fun resources(): PdfDict = ctx.dict("Font" to fontsRef)

    fun paint(layout: XfaLayout, decoder: ImageDecoder?): ByteArray {
        val pageImages = Images(ctx, decoder)
        val fields = PdfArray(ctx)
        val radios = LinkedHashMap<String, Pair<PdfDict, PdfRef>>()
        for (lp in layout.pages) {
            val page = out.addPage(lp.width.toDouble(), lp.height.toDouble())
            val ops = ArrayList<String>()
            val h = lp.height.toDouble()
            val xobjects = PdfDict(ctx)
            lp.html?.let { walk(it, lp, IDENTITY_CSS, null, false, h, ops, pageImages, xobjects) }
            val res = resources()
            if (xobjects.keys().isNotEmpty()) res.set("XObject", xobjects)
            page.node.set("Resources", res)
            val stream = PdfContentStream(PdfDict(ctx), ops)
            page.node.set("Contents", ctx.register(stream))
            val annots = PdfArray(ctx)
            for (item in lp.items) if (item.kind == "field") widget(item, page.ref, h, fields, radios)?.let { annots.push(it) }
            if (annots.size() > 0) page.node.set("Annots", annots)
        }
        pageImages.flush()
        val acro = ctx.dict("Fields" to fields, "DR" to resources())
        out.catalog.set("AcroForm", ctx.register(acro))
        return out.saveClassic()
    }

    // `owner`: the draw or field the element belongs to; `caption`: the element is inside the owner's caption.
    private fun walk(e: H, lp: XfaLayoutPage, outer: DoubleArray, owner: XfaNode?, caption: Boolean, pageH: Double, ops: MutableList<String>, imgs: Images, xobjects: PdfDict) {
        if (e.style["display"] == "none" || e.style["visibility"] == "hidden") return
        val box = lp.boxes[e] ?: return
        val ownTf = lp.transforms[e]
        val m = ownTf?.let { affine(outer, it) } ?: outer
        if (ownTf != null) {
            // The same transform in PDF space, where y goes up from the page's foot.
            val flip = doubleArrayOf(1.0, 0.0, 0.0, -1.0, 0.0, pageH)
            ops.add("q ${affine(flip, affine(ownTf, flip)).joinToString(" ") { num(it) }} cm")
        }
        var own = owner
        var inCaption = caption
        if ("xfaDraw" in e.cls || "xfaField" in e.cls) { own = e.attrs.node; inCaption = false }
        if ("xfaField" in e.cls && m !== IDENTITY_CSS) e.attrs.node?.let { turns[it] = m }
        if ("xfaCaption" in e.cls) inCaption = true
        if ("xfaBorder" in e.cls) border(e, box, own?.child("border"), pageH, ops)
        if (e.name == "button" && own != null) own.child("border")?.let { buttonBorder(it, box, pageH, ops) }
        if ("xfaField" in e.cls && own != null && uiKind(own) == "signature" && own.child("border") == null) {
            ops.add("q 0.5 w 0.5 G ${rect(box[0] + 0.25, pageH - box[1] - box[3] + 0.25, box[2] - 0.5, box[3] - 0.5)} S Q")
        }
        if (own != null) when {
            "xfaRich" in e.cls -> {
                val source = if (inCaption) own.child("caption") else own
                if (source != null) text(source, e, box, pageH, ops)
            }
            e.name == "svg" -> shape(own, box, pageH, ops)
            e.name == "img" -> image(own, box, pageH, ops, imgs, xobjects)
        }
        // A wrapper's border comes before the draw or field it frames, as its sibling.
        val wrapped = if ("xfaWrapper" in e.cls) e.children.firstOrNull { "xfaDraw" in it.cls || "xfaField" in it.cls }?.attrs?.node else null
        for (c in e.children) walk(c, lp, m, if ("xfaBorder" in c.cls) wrapped ?: own else own, inCaption, pageH, ops, imgs, xobjects)
        if (ownTf != null) ops.add("Q")
    }

    /**
     * A border as Border.$toStyle styles it: the fill under it, each edge in its colour (missing edges repeat the last),
     * and with a corner radius, one rounded outline in the top edge's width and colour.
     */
    private fun border(e: H, b: DoubleArray, node: XfaNode?, pageH: Double, ops: MutableList<String>) {
        val w = e.style["borderWidth"]?.trim()?.split(Regex("\\s+"))?.map { it.removeSuffix("px").toDoubleOrNull() ?: 0.0 } ?: return
        val (t, r, bo, l) = when (w.size) { 1 -> listOf(w[0], w[0], w[0], w[0]); 2 -> listOf(w[0], w[1], w[0], w[1]); 3 -> listOf(w[0], w[1], w[2], w[1]); else -> w.take(4) }
        val y = pageH - b[1] - b[3]
        val colours = edgeColours(node)
        val radius = cornerRadius(node)
        val fill = borderFill(node)
        ops.add("q")
        if (radius > 0) {
            val inset = t / 2
            val path = roundedRect(b[0] + inset, y + inset, b[2] - t, b[3] - t, maxOf(0.0, radius - inset))
            fill?.let { ops.add("$it $path f") }
            if (t > 0) ops.add("${num(t)} w ${colours[0].replace(" rg", " RG")} $path S")
        } else {
            fill?.let { ops.add("$it ${rect(b[0], y, b[2], b[3])} f") }
            if (t > 0) ops.add("${colours[0]} ${rect(b[0], y + b[3] - t, b[2], t)} f")
            if (r > 0) ops.add("${colours[1]} ${rect(b[0] + b[2] - r, y, r, b[3])} f")
            if (bo > 0) ops.add("${colours[2]} ${rect(b[0], y, b[2], bo)} f")
            if (l > 0) ops.add("${colours[3]} ${rect(b[0], y, l, b[3])} f")
        }
        ops.add("Q")
    }

    /** A button's border, which pdf.js puts on the button itself: its fill and an outline in each edge's thickness. */
    private fun buttonBorder(node: XfaNode, b: DoubleArray, pageH: Double, ops: MutableList<String>) {
        val y = pageH - b[1] - b[3]
        val edges = edges(node)
        val t = edges.firstOrNull()?.let { edgeThickness(it) } ?: 0.5
        val radius = cornerRadius(node)
        val path = if (radius > 0) roundedRect(b[0] + t / 2, y + t / 2, b[2] - t, b[3] - t, maxOf(0.0, radius - t / 2)) else rect(b[0] + t / 2, y + t / 2, b[2] - t, b[3] - t)
        ops.add("q")
        borderFill(node)?.let { ops.add("$it $path f") }
        if (t > 0) ops.add("${num(t)} w ${edgeColours(node)[0].replace(" rg", " RG")} $path S")
        ops.add("Q")
    }

    /** A draw's or caption's text in its rich-text box, wrapped as TextMeasure wraps it, aligned by its para. */
    private fun text(n: XfaNode, e: H, b: DoubleArray, pageH: Double, ops: MutableList<String>) {
        val value = n.child("value") ?: return
        val pad = padding(e.style)
        val left = b[0] + pad[3]
        val top = b[1] + pad[0]
        val width = b[2] - pad[1] - pad[3]
        val height = b[3] - pad[0] - pad[2]
        val lines = measure(n, value, width) ?: return
        val para = n.child("para")
        val total = lines.sumOf { it.height }
        var y = top + when (option(para?.attr("vAlign"), "top", "bottom", "middle")) { "middle" -> (height - total) / 2; "bottom" -> height - total; else -> 0.0 }
        val align = option(para?.attr("hAlign"), "left", "center", "justify", "justifyAll", "radix", "right")
        ops.add("q ${color(fontOf(n)?.child("fill")?.takeIf { visible(it) }?.child("color"), "rg")}")
        for (line in lines) {
            drawLine(line, left, y, width, align, pageH, ops)
            y += line.height
        }
        ops.add("Q")
    }

    // The node's font, or its nearest ancestor's.
    private fun fontOf(n: XfaNode): XfaNode? {
        var p: XfaNode? = n
        while (p != null) { p.child("font")?.let { return it }; p = p.parent }
        return null
    }

    // html_utils.js layoutNode's measure: the node's font (or an ancestor's), its para's line height and margins.
    private fun measure(n: XfaNode, value: XfaNode, width: Double): List<TextLine>? {
        val font = fontOf(n)
        var lineHeight: Double? = null
        var margin: ParaMargin? = null
        n.child("para")?.let { para ->
            fun opt(a: String) = para.attr(a).takeUnless { it.isNullOrEmpty() }?.let { measurement(it, "0pt") }
            lineHeight = opt("lineHeight")
            margin = ParaMargin(opt("spaceAbove") ?: 0.0, opt("spaceBelow") ?: 0.0, opt("marginLeft") ?: 0.0, opt("marginRight") ?: 0.0)
        }
        val m = TextMeasure(font?.let { fontSpec(it) }, margin, lineHeight, finder)
        val body = value.child("exData")?.takeIf { it.attr("contentType") == "text/html" }?.children?.firstOrNull { it.ns == XfaNs.XHTML }
        if (body != null) pushGlyphs(body, m) else m.addString(valueText(value)?.takeIf { it.isNotEmpty() } ?: return null)
        val lines = ArrayList<TextLine>()
        // pdf.js sized an auto box 2 % wider than the text, so the box's width gives its lines.
        m.compute(width + 0.01, lines)
        return lines
    }

    private fun drawLine(line: TextLine, left: Double, top: Double, width: Double, align: String, pageH: Double, ops: MutableList<String>) {
        val shown = line.glyphs.dropLastWhile { it.char == " " }
        if (shown.none { it.font != null }) return
        val w = shown.sumOf { it.width }
        var x = left + when (align) { "center" -> (width - w) / 2; "right" -> width - w; else -> 0.0 }
        val first = shown.first { it.font != null }
        val f = first.font!!
        val ascent = (f.ascent ?: 0.8) * first.size
        val lineBox = (f.lineHeight ?: 1.2) * first.size
        val baseline = pageH - (top + (line.height - lineBox) / 2 + ascent)
        ops.add("BT")
        var current: Pair<XfaPdfFont, Double>? = null
        for (g in shown) {
            val font = g.font
            val code = font?.codeOf(g.char)
            if (font != null && code != null) {
                if (current?.first !== font || current.second != g.size) {
                    current = font to g.size
                    ops.add("/${fontKeys[font.font.dict]} ${num(g.size)} Tf")
                }
                ops.add("1 0 0 1 ${num(x)} ${num(baseline)} Tm <${"%02X".format(code)}> Tj")
            }
            x += g.width
        }
        ops.add("ET")
    }

    /**
     * A draw's line, rectangle or arc, as pdf.js's svg draws it: edge thickness and colour, a horizontal or vertical
     * line when thin, a rectangle's rounded corners and fill, an arc's fill and its sweep counter-clockwise from its
     * start angle (degrees from three o'clock), a whole ellipse for 360.
     */
    private fun shape(draw: XfaNode, b: DoubleArray, pageH: Double, ops: MutableList<String>) {
        val content = draw.child("value")?.children?.firstOrNull { it.name == "line" || it.name == "rectangle" || it.name == "arc" } ?: return
        val edge = content.child("edge")
        val thickness = edge?.let { edgeThickness(it) } ?: 0.5
        if (content.name == "arc") { arc(content, edge, thickness, b, pageH, ops); return }
        if (thickness <= 0) return
        val x0 = b[0]
        val y1 = pageH - b[1]
        val y0 = y1 - b[3]
        ops.add("q ${num(thickness)} w ${color(edge?.child("color"), "RG")}")
        if (content.name == "line") {
            val w = draw.attr("w")?.let { measurement(it) } ?: b[2]
            val h = draw.attr("h")?.let { measurement(it) } ?: b[3]
            when {
                w <= thickness -> ops.add("${num(x0 + b[2] / 2)} ${num(y0)} m ${num(x0 + b[2] / 2)} ${num(y1)} l S")
                h <= thickness -> ops.add("${num(x0)} ${num(y1 - thickness / 2)} m ${num(x0 + b[2])} ${num(y1 - thickness / 2)} l S")
                content.attr("slope") == "\\" -> ops.add("${num(x0)} ${num(y1)} m ${num(x0 + b[2])} ${num(y0)} l S")
                else -> ops.add("${num(x0)} ${num(y0)} m ${num(x0 + b[2])} ${num(y1)} l S")
            }
        } else {
            val fill = content.child("fill")?.takeIf { visible(it) }?.child("color")
            val radius = cornerRadius(content)
            val r = if (radius > 0) roundedRect(x0 + thickness / 2, y0 + thickness / 2, b[2] - thickness, b[3] - thickness, maxOf(0.0, radius - thickness / 2))
                else rect(x0 + thickness / 2, y0 + thickness / 2, b[2] - thickness, b[3] - thickness)
            ops.add(if (fill != null) "${color(fill, "rg")} $r B" else "$r S")
        }
        ops.add("Q")
    }

    private fun arc(arc: XfaNode, edge: XfaNode?, thickness: Double, b: DoubleArray, pageH: Double, ops: MutableList<String>) {
        val fill = arc.child("fill")?.takeIf { visible(it) }?.child("color")
        if (thickness <= 0 && fill == null) return
        val sweep = arc.attr("sweepAngle")?.trim()?.toDoubleOrNull() ?: 360.0
        val start = arc.attr("startAngle")?.trim()?.toDoubleOrNull() ?: 0.0
        val cx = b[0] + b[2] / 2
        val cy = pageH - b[1] - b[3] / 2
        val path = if (sweep == 360.0) ellipse(cx, cy, b[2] / 2, b[3] / 2) else arcPath(cx, cy, b[2] / 2, b[3] / 2, start, sweep)
        val paint = when {
            fill != null && thickness > 0 -> "B"
            fill != null -> "f"
            else -> "S"
        }
        ops.add("q ${num(thickness)} w ${color(edge?.child("color"), "RG")} ${fill?.let { color(it, "rg") } ?: ""} $path $paint Q")
    }

    /** A draw's embedded image (base64 PNG, JPEG or GIF) fitted in its box, keeping its shape unless aspect is "fill". */
    private fun image(draw: XfaNode, b: DoubleArray, pageH: Double, ops: MutableList<String>, imgs: Images, xobjects: PdfDict) {
        val node = draw.child("value")?.child("image") ?: return
        val format = when (node.attr("contentType")?.trim()?.lowercase()) { "image/png" -> "png"; "image/jpeg", "image/jpg" -> "jpeg"; "image/gif" -> "gif"; else -> return }
        val data = try { java.util.Base64.getMimeDecoder().decode(node.text().trim()) } catch (e: IllegalArgumentException) { return }
        val img = try { imgs.embed(SignatureImage(format, data)) } catch (e: com.pagepatch.core.PdfError) { return }
        val key = "Im${xobjects.keys().size}"
        xobjects.set(key, img.ref)
        var w = b[2]
        var h = b[3]
        if (node.attr("aspect")?.trim() != "fill" && img.width > 0 && img.height > 0) {
            val s = minOf(b[2] / img.width, b[3] / img.height)
            w = img.width * s
            h = img.height * s
        }
        ops.add("q ${num(w)} 0 0 ${num(h)} ${num(b[0])} ${num(pageH - b[1] - h)} cm /$key Do Q")
    }

    /** The AcroForm field (or radio button kid) of a laid-out XFA field, with its value drawn; null when it isn't fillable here. */
    private fun widget(item: XfaLayoutItem, page: PdfRef, pageH: Double, fields: PdfArray, radios: MutableMap<String, Pair<PdfDict, PdfRef>>): PdfRef? {
        val field = item.node
        val ui = item.ui ?: return null
        val name = acroName(field, item.path) ?: return null
        val kind = uiKind(field)
        if (kind in setOf("button", "signature", "imageEdit", "barcode")) return null
        val rect = ctx.array(PdfNumber(ui[0]), PdfNumber(pageH - ui[1] - ui[3]), PdfNumber(ui[0] + ui[2]), PdfNumber(pageH - ui[1]))
        val w = ctx.dict("Type" to PdfName.of("Annot"), "Subtype" to PdfName.of("Widget"), "Rect" to rect, "P" to page, "F" to PdfNumber(4.0))
        val readOnly = field.attr("access")?.trim() in setOf("readOnly", "protected", "nonInteractive") || field in calculated || exclGroupOf(field)?.let { it in calculated } == true
        val ref = ctx.register(w)
        // A turned field: its appearance is drawn unturned and its matrix turns it into the rectangle.
        var aw = ui[2]
        var ah = ui[3]
        val matrix = turns[field]?.let { t ->
            val g = doubleArrayOf(t[0], -t[1], -t[2], t[3], 0.0, 0.0)
            if (Math.abs(g[0]) < 0.5) { aw = ui[3]; ah = ui[2] }
            val r = Math.floorMod(Math.round(Math.toDegrees(Math.atan2(g[1], g[0]))).toInt(), 360)
            if (r != 0) w.set("MK", ctx.dict("R" to PdfNumber(r.toDouble())))
            g.takeIf { r != 0 }
        }
        if (kind == "checkButton") {
            val on = checkValues(field).first
            val group = exclGroupOf(field)
            val checked = item.value == on
            val round = group != null || field.child("ui")?.child("checkButton")?.attr("shape")?.trim() == "round"
            w.set("AP", ctx.dict("N" to ctx.dict(on to check(aw, ah, true, round, matrix), "Off" to check(aw, ah, false, round, matrix))))
            w.set("AS", PdfName.of(if (checked) on else "Off"))
            if (group == null) {
                w.set("FT", PdfName.of("Btn"))
                w.set("T", pdfText(name))
                w.set("V", PdfName.of(if (checked) on else "Off"))
                if (readOnly) w.set("Ff", PdfNumber(1.0))
                fields.push(ref)
            } else {
                val (parent, parentRef) = radios.getOrPut(name) {
                    val d = ctx.dict("FT" to PdfName.of("Btn"), "T" to pdfText(name), "Ff" to PdfNumber((FLAG_RADIO or FLAG_NO_TOGGLE).toDouble()), "Kids" to PdfArray(ctx), "V" to PdfName.of("Off"))
                    d to ctx.register(d).also { fields.push(it) }
                }
                w.set("Parent", parentRef)
                (parent.lookup("Kids") as PdfArray).push(ref)
                if (checked) parent.set("V", PdfName.of(on))
            }
            return ref
        }
        val font = fieldFont(field)
        val size = font?.second ?: 10.0
        val key = font?.first?.let { fontKeys[it.font.dict] }
        w.set("T", pdfText(name))
        if (key != null) w.set("DA", pdfText("/$key ${num(size)} Tf 0 g"))
        var flags = if (readOnly) 1 else 0
        val shown: String
        var multi = false
        if (kind == "choiceList") {
            val options = choiceOptions(field)
            w.set("FT", PdfName.of("Ch"))
            flags = flags or FLAG_COMBO
            w.set("Opt", ctx.array(*options.map { (save, display) -> ctx.array(pdfText(save), pdfText(display)) }.toTypedArray()))
            w.set("V", pdfText(item.value.orEmpty()))
            shown = options.firstOrNull { it.first == item.value }?.second.orEmpty()
        } else {
            w.set("FT", PdfName.of("Tx"))
            val edit = field.child("ui")?.child("textEdit")
            multi = edit?.attr("multiLine")?.trim() == "1"
            if (multi) flags = flags or FLAG_MULTILINE
            field.child("value")?.child("text")?.attr("maxChars")?.trim()?.toIntOrNull()?.takeIf { it > 0 }?.let { w.set("MaxLen", PdfNumber(it.toDouble())) }
            // The field holds the value as the user edits it and shows it through its display picture.
            w.set("V", pdfText(xfaEditText(field, item.value.orEmpty(), locales)))
            shown = xfaDisplayText(field, item.value.orEmpty(), locales)
        }
        if (flags != 0) w.set("Ff", PdfNumber(flags.toDouble()))
        w.set("AP", ctx.dict("N" to ctx.register(valueAppearance(field, shown, aw, ah, multi, name in invalid, matrix))))
        fields.push(ref)
        return ref
    }

    private fun fieldFont(field: XfaNode): Pair<XfaPdfFont, Double>? {
        var font = field.child("font")
        var p = field.parent
        while (font == null && p != null) { font = p.child("font"); p = p.parent }
        val m = TextMeasure(font?.let { fontSpec(it) }, null, null, finder)
        m.addString("x")
        val lines = ArrayList<TextLine>()
        m.compute(Double.MAX_VALUE, lines)
        val g = lines.firstOrNull()?.glyphs?.firstOrNull() ?: return null
        return g.font?.let { it to g.size }
    }

    private fun valueAppearance(field: XfaNode, text: String, w: Double, h: Double, multi: Boolean, invalid: Boolean, matrix: DoubleArray?): PdfContentStream {
        val ops = ArrayList<String>()
        if (invalid) ops.add("q 0.85 0.1 0.1 RG 1.5 w ${rect(0.75, 0.75, w - 1.5, h - 1.5)} S Q")
        if (text.isNotEmpty()) {
            var font = field.child("font")
            var p = field.parent
            while (font == null && p != null) { font = p.child("font"); p = p.parent }
            val m = TextMeasure(font?.let { fontSpec(it) }, null, null, finder)
            m.addString(if (multi) text else text.replace(Regex("[\r\n]+"), " "))
            val lines = ArrayList<TextLine>()
            m.compute(if (multi) w - 2 * PAD else Double.MAX_VALUE, lines)
            val total = lines.sumOf { it.height }
            var y = if (multi) PAD else (h - total) / 2
            val align = option(field.child("para")?.attr("hAlign"), "left", "center", "justify", "justifyAll", "radix", "right")
            ops.add("/Tx BMC q ${rect(0.0, 0.0, w, h)} W n")
            for (line in lines) { drawLine(line, PAD, y, w - 2 * PAD, align, h, ops); y += line.height }
            ops.add("Q EMC")
        }
        return form(ops, w, h, matrix)
    }

    private fun check(w: Double, h: Double, on: Boolean, round: Boolean, matrix: DoubleArray?): PdfRef {
        val s = minOf(w, h)
        val x = (w - s) / 2
        val y = (h - s) / 2
        val ops = arrayListOf("q 0 G 0.75 w")
        if (round) ops.add(circle(x + s / 2, y + s / 2, s / 2 - 0.5) + " S") else ops.add(rect(x + 0.5, y + 0.5, s - 1, s - 1) + " S")
        if (on) {
            if (round) ops.add("0 g " + circle(x + s / 2, y + s / 2, s / 4) + " f")
            else ops.add("${num(1.5)} w ${num(x + s * 0.2)} ${num(y + s * 0.5)} m ${num(x + s * 0.42)} ${num(y + s * 0.25)} l ${num(x + s * 0.8)} ${num(y + s * 0.78)} l S")
        }
        ops.add("Q")
        return ctx.register(form(ops, w, h, matrix))
    }

    private fun form(ops: List<String>, w: Double, h: Double, matrix: DoubleArray? = null): PdfContentStream {
        val d = ctx.dict(
            "Type" to PdfName.of("XObject"), "Subtype" to PdfName.of("Form"),
            "BBox" to ctx.array(PdfNumber(0.0), PdfNumber(0.0), PdfNumber(w), PdfNumber(h)), "Resources" to resources(),
        )
        matrix?.let { m -> d.set("Matrix", ctx.array(*m.map { PdfNumber(it) }.toTypedArray())) }
        return PdfContentStream(d, ops.toMutableList())
    }
}

private const val PAD = 1.0
private val IDENTITY_CSS = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
private const val FLAG_MULTILINE = 1 shl 12
private const val FLAG_NO_TOGGLE = 1 shl 14
private const val FLAG_RADIO = 1 shl 15
private const val FLAG_COMBO = 1 shl 17

/** A choice list's options as ChoiceList.$toHTML lists them: saved value (or the shown one) and shown text. */
internal fun choiceOptions(field: XfaNode): List<Pair<String, String>> {
    val lists = field.children("items")
    if (lists.isEmpty()) return emptyList()
    var shown = 0
    var save = 0
    if (lists.size == 2) {
        shown = lists[0].attr("save")?.trim()?.toIntOrNull()?.takeIf { it == 1 } ?: 0
        save = 1 - shown
    }
    val displayed = itemTexts(lists[shown])
    val values = itemTexts(lists[save])
    return displayed.indices.map { i -> (values.getOrNull(i).takeUnless { it.isNullOrEmpty() } ?: displayed[i].orEmpty()) to displayed[i].orEmpty() }
}

private fun rect(x: Double, y: Double, w: Double, h: Double) = "${num(x)} ${num(y)} ${num(w)} ${num(h)} re"

private fun visible(n: XfaNode) = option(n.attr("presence"), "visible", "hidden", "inactive", "invisible") == "visible"

private fun edgeThickness(edge: XfaNode) = if (visible(edge)) measurement(edge.attr("thickness"), "0.5pt") else 0.0

// Border.$getExtra: the edges, the last repeated up to four (a default black one without any).
private fun edges(border: XfaNode?): List<XfaNode> = border?.children("edge").orEmpty()

private fun edgeColours(border: XfaNode?): List<String> {
    val e = edges(border)
    return (0 until 4).map { i -> color((e.getOrNull(i) ?: e.lastOrNull())?.child("color"), "rg") }
}

private fun borderFill(border: XfaNode?): String? = border?.child("fill")?.takeIf { visible(it) }?.child("color")?.let { color(it, "rg") }

private fun cornerRadius(n: XfaNode?): Double = n?.children("corner")?.firstOrNull()?.let { measurement(it.attr("radius"), "0in") } ?: 0.0

// A quarter circle drawn as one cubic Bézier curve has its control points this far along the tangents.
private const val KAPPA = 0.5522847498

private fun roundedRect(x: Double, y: Double, w: Double, h: Double, radius: Double): String {
    val r = minOf(radius, w / 2, h / 2)
    if (r <= 0) return rect(x, y, w, h)
    val k = r * (1 - KAPPA)
    val x1 = x + w
    val y1 = y + h
    return listOf(
        "${num(x + r)} ${num(y)} m", "${num(x1 - r)} ${num(y)} l", "${num(x1 - k)} ${num(y)} ${num(x1)} ${num(y + k)} ${num(x1)} ${num(y + r)} c",
        "${num(x1)} ${num(y1 - r)} l", "${num(x1)} ${num(y1 - k)} ${num(x1 - k)} ${num(y1)} ${num(x1 - r)} ${num(y1)} c",
        "${num(x + r)} ${num(y1)} l", "${num(x + k)} ${num(y1)} ${num(x)} ${num(y1 - k)} ${num(x)} ${num(y1 - r)} c",
        "${num(x)} ${num(y + r)} l", "${num(x)} ${num(y + k)} ${num(x + k)} ${num(y)} ${num(x + r)} ${num(y)} c", "h",
    ).joinToString(" ")
}

private fun ellipse(cx: Double, cy: Double, rx: Double, ry: Double): String = arcPath(cx, cy, rx, ry, 0.0, 360.0) + " h"

// An elliptical arc from `start` through `sweep` degrees, counter-clockwise in PDF space, in curves of at most 90°.
private fun arcPath(cx: Double, cy: Double, rx: Double, ry: Double, start: Double, sweep: Double): String {
    val parts = maxOf(1, Math.ceil(Math.abs(sweep) / 90).toInt())
    val step = Math.toRadians(sweep) / parts
    var a = Math.toRadians(start)
    fun pt(ux: Double, uy: Double) = "${num(cx + rx * ux)} ${num(cy + ry * uy)}"
    val out = StringBuilder("${pt(Math.cos(a), Math.sin(a))} m")
    val k = 4.0 / 3 * Math.tan(step / 4)
    for (i in 0 until parts) {
        val b = a + step
        out.append(" ").append(pt(Math.cos(a) - k * Math.sin(a), Math.sin(a) + k * Math.cos(a)))
            .append(" ").append(pt(Math.cos(b) + k * Math.sin(b), Math.sin(b) - k * Math.cos(b)))
            .append(" ").append(pt(Math.cos(b), Math.sin(b))).append(" c")
        a = b
    }
    return out.toString()
}

private fun circle(cx: Double, cy: Double, r: Double): String {
    val k = 0.5523 * r
    return "${num(cx + r)} ${num(cy)} m " +
        "${num(cx + r)} ${num(cy + k)} ${num(cx + k)} ${num(cy + r)} ${num(cx)} ${num(cy + r)} c " +
        "${num(cx - k)} ${num(cy + r)} ${num(cx - r)} ${num(cy + k)} ${num(cx - r)} ${num(cy)} c " +
        "${num(cx - r)} ${num(cy - k)} ${num(cx - k)} ${num(cy - r)} ${num(cx)} ${num(cy - r)} c " +
        "${num(cx + k)} ${num(cy - r)} ${num(cx + r)} ${num(cy - k)} ${num(cx + r)} ${num(cy)} c h"
}

/** An XFA color element's "r,g,b" value as a colour operator; black without one. */
private fun color(c: XfaNode?, op: String): String {
    val v = c?.attr("value")?.split(',')?.mapNotNull { it.trim().toDoubleOrNull() }?.takeIf { it.size == 3 } ?: listOf(0.0, 0.0, 0.0)
    return v.joinToString(" ") { num(it.coerceIn(0.0, 255.0) / 255) } + " $op"
}

private fun padding(style: Map<String, String>): DoubleArray {
    fun px(s: String?) = s?.trim()?.removeSuffix("px")?.toDoubleOrNull() ?: 0.0
    val p = DoubleArray(4)
    style["padding"]?.trim()?.split(Regex("\\s+"))?.map { px(it) }?.let { v ->
        when (v.size) { 1 -> p.fill(v[0]); 2 -> { p[0] = v[0]; p[2] = v[0]; p[1] = v[1]; p[3] = v[1] }; 3 -> { p[0] = v[0]; p[1] = v[1]; p[3] = v[1]; p[2] = v[2] }; else -> for (i in 0..3) p[i] = v[i] }
    }
    style["paddingTop"]?.let { p[0] = px(it) }
    style["paddingRight"]?.let { p[1] = px(it) }
    style["paddingBottom"]?.let { p[2] = px(it) }
    style["paddingLeft"]?.let { p[3] = px(it) }
    return p
}
