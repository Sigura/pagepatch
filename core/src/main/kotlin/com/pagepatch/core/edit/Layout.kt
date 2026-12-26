package com.pagepatch.core.edit

import com.pagepatch.core.PdfError
import com.pagepatch.core.Rect
import com.pagepatch.core.apply
import com.pagepatch.core.content.Operand
import com.pagepatch.core.content.serializeOperand
import com.pagepatch.core.fonts.PathCmd
import com.pagepatch.core.invert
import com.pagepatch.core.jsHypot
import com.pagepatch.core.model.BoxInternal
import com.pagepatch.core.model.RunInternal
import com.pagepatch.core.mul
import com.pagepatch.core.pdf.JsNumber
import com.pagepatch.core.rectFromPoints
import com.pagepatch.core.translate
import java.math.BigDecimal
import java.math.RoundingMode

/** Port of edit/layout.ts. */

class GlyphCounts(var original: Int = 0, var composed: Int = 0, var fallback: Int = 0, var substitute: Int = 0)

class BoxLayout(
    /** Content-stream operators drawing the new text (q … Q), empty when glyphs are missing. */
    val content: String,
    val bbox: Rect,
    val glyphs: GlyphCounts,
    val missing: List<String>,
    val reason: String?,
    val warnings: List<String>,
)

/** A glyph of the Unicode font for the invisible text layer: its bytes and width in 1/1000 em. */
class LayerGlyph(val bytes: IntArray, val width: Double)

/** How the box text is turned into glyphs, and the font resources the glyph items refer to (slot 0: the first run's font). */
class BoxEncoding(
    val encode: (String) -> EncodeResult,
    val fontKeys: MutableList<String>,
    /** Unicode font for the invisible (3 Tr) text layer over emulated glyphs. */
    var layer: Layer? = null,
) {
    class Layer(val font: Int, val glyph: (String) -> LayerGlyph?)
}

fun originalEncoding(box: BoxInternal): BoxEncoding {
    val r0 = box.runs[0]
    return BoxEncoding({ p -> encodeForFont(r0.font, p) }, mutableListOf(r0.state.fontKey))
}

/** setTextStyle overrides: fill colour operators, alignment, baseline distance in multiples of the font size. */
class LayoutStyle(val fill: List<String>? = null, val align: String? = null, val lineSpacing: Double? = null)

/**
 * A glyph position of the original line, in the first run's text space. `virtual`: a space shown as a gap
 * (code -2); code -1 marks a run in another style, which ends position matching.
 */
private class OrigGlyph(val code: Int, val unicode: String, val x: Double, val virtual: Boolean)
private class OrigLine(val x0: Double, val x1: Double, val y: Double, val glyphs: List<OrigGlyph>)
private class OutLine(val items: List<EncodedItem>, val paragraphEnd: Boolean)
private class Placed(val items: List<EncodedItem>, val paragraphEnd: Boolean, val offsets: DoubleArray, var width: Double, val exact: Boolean)

/** `n.toFixed(4)` without trailing zeros; tiny values and -0 print as 0. */
internal fun fmt(n: Double): String {
    val v = if (Math.abs(n) < 1e-9) 0.0 else n
    val fixed = if (v.isNaN()) "NaN" else BigDecimal(v).setScale(4, RoundingMode.HALF_UP).toPlainString()
    val s = if (fixed.contains('.')) fixed.trimEnd('0').trimEnd('.') else fixed
    return if (s == "-0") "0" else s
}

private fun sameStyle(a: RunInternal, b: RunInternal) =
    a.font === b.font && a.state.size == b.state.size && a.state.hScale == b.state.hScale && a.state.charSpacing == b.state.charSpacing && a.state.wordSpacing == b.state.wordSpacing

private fun isSpace(it: EncodedItem) = it.ch == " "

private const val HEX = "0123456789abcdef"

internal fun hex(bytes: IntArray): String = buildString {
    append('<')
    for (b in bytes) append(HEX[(b shr 4) and 0xf]).append(HEX[b and 0xf])
    append('>')
}

private fun utf16Hex(text: String): String {
    val units = ArrayList<Int>()
    units.add(0xfe); units.add(0xff)
    for (c in text) { units.add(c.code shr 8); units.add(c.code and 0xff) }
    return hex(units.toIntArray())
}

private fun pathOps(path: List<PathCmd>): String = path.joinToString(" ") { c ->
    if (c.op == 'Z') "h" else c.p.joinToString(" ") { fmt(it) } + " " + when (c.op) { 'M' -> "m"; 'L' -> "l"; else -> "c" }
}

private val FILL_OP = Regex(" (g|rg|k|cs|sc|scn)$")
private fun strokeFromFill(ops: List<String>) = ops.map { o -> FILL_OP.replace(o) { it.value.uppercase() } }

private fun js(v: Double) = JsNumber.toJsString(v)

/**
 * Lays out replacement text with the box's first run style (font resource, size, Tc/Tw/Tz/Ts/Tr, fill colour)
 * in that run's text space. Lines keep the original baselines and start positions; glyphs that match the
 * original line keep their original positions (kerning, TJ gaps). `wrapWidth` (user space) replaces the
 * original line width, after a resize.
 */
fun layoutBox(box: BoxInternal, text: String, overflow: String?, enc: BoxEncoding = originalEncoding(box), wrapWidth: Double? = null, style: LayoutStyle = LayoutStyle()): BoxLayout {
    val r0 = box.runs[0]
    val font = r0.font
    val st = r0.state
    val fs = st.size
    val th = st.hScale
    val frame = mul(r0.tm, r0.ctm)
    val inv = invert(frame)
    if (inv == null || fs == 0.0 || th == 0.0) throw PdfError(PdfError.Code.UNSUPPORTED, "Box ${box.id} has a degenerate text matrix")
    fun local(r: RunInternal, x: Double): DoubleArray { val p = apply(mul(r.tm, r.ctm), x, 0.0); return apply(inv, p[0], p[1]) }
    val warnings = ArrayList<String>()
    if (box.runs.any { !sameStyle(it, r0) }) warnings.add("Mixed fonts or sizes in this box were replaced by the first run's style")

    fun advance(it: EncodedItem): Double {
        val ws = it is EncodedItem.Gap || (it is EncodedItem.Glyph && (it.wordSpace ?: it.isWordSpace))
        return ((it.width / 1000) * fs + st.charSpacing + (if (ws) st.wordSpacing else 0.0)) * th
    }
    // Advance the viewer applies after showing the item (emulated glyphs and gaps show nothing).
    fun rendered(it: EncodedItem) = if (it is EncodedItem.Glyph) ((it.width / 1000) * fs + st.charSpacing + (if (it.isWordSpace) st.wordSpacing else 0.0)) * th else 0.0
    fun sameGlyph(it: EncodedItem, og: OrigGlyph) = when {
        og.virtual -> isSpace(it)
        it is EncodedItem.Glyph && it.font == 0 -> it.code == og.code
        else -> it !is EncodedItem.Gap && it.ch == og.unicode
    }

    val origLines = box.lines.map { l ->
        val glyphs = ArrayList<OrigGlyph>()
        var prevEnd: Double? = null
        var prevUnicode = ""
        var x1 = Double.NEGATIVE_INFINITY
        for (r in l.runs) {
            x1 = maxOf(x1, local(r, r.advance)[0])
            if (!sameStyle(r, r0)) {
                glyphs.add(OrigGlyph(-1, "", 0.0, false))
                prevEnd = null
                continue
            }
            r.codes.forEachIndexed { k, g ->
                val x = local(r, r.glyphX[k])[0]
                // Mirrors the extractor, which inserts a space for large TJ gaps and gaps between runs.
                val pe = prevEnd
                if (pe != null && x - pe > 0.2 * fs * th && g.unicode != " " && prevUnicode != " ") glyphs.add(OrigGlyph(-2, " ", pe, true))
                glyphs.add(OrigGlyph(g.code, g.unicode, x, false))
                prevEnd = x + ((g.width / 1000) * fs + st.charSpacing + (if (g.isWordSpace) st.wordSpacing else 0.0)) * th
                prevUnicode = g.unicode
            }
        }
        val o = local(l.runs[0], 0.0)
        OrigLine(o[0], x1, o[1], glyphs)
    }
    val left = origLines.minOf { it.x0 }
    val right = origLines.maxOf { it.x1 }
    val boxW = if (wrapWidth != null) wrapWidth / jsHypot(frame[0], frame[1]) else right - left
    val n0 = origLines.size
    val origPitch = if (n0 > 1) (origLines[0].y - origLines[n0 - 1].y) / (n0 - 1) else fs * 1.2
    val pitch = if (style.lineSpacing != null) style.lineSpacing * fs else origPitch
    val align = style.align ?: box.align
    // An explicit alignment repositions every line inside the box, including lines that kept their original glyphs.
    val realign = style.align != null

    val paragraphs = text.split("\n").map { enc.encode(it) }
    val missing = paragraphs.flatMap { it.missing }.distinct()
    val reason = paragraphs.firstOrNull { it.reason != null }?.reason
    val glyphs = GlyphCounts()
    if (missing.isNotEmpty() || reason != null) return BoxLayout("", box.bbox, glyphs, missing, reason, warnings)

    val mode = overflow ?: if (n0 > 1 || wrapWidth != null) "wrap" else "overflow"
    val lines = ArrayList<OutLine>()
    fun width(items: List<EncodedItem>) = items.fold(0.0) { s, it -> s + advance(it) }
    for (p in paragraphs) {
        if (mode != "wrap") {
            lines.add(OutLine(p.items, true))
            continue
        }
        var cur = ArrayList<EncodedItem>()
        var curW = 0.0
        var word = ArrayList<EncodedItem>()
        fun flushWord() {
            val w = width(word)
            if (cur.isNotEmpty() && curW + w > boxW + 0.01 * fs) {
                while (cur.isNotEmpty() && isSpace(cur.last())) cur.removeAt(cur.size - 1)
                lines.add(OutLine(cur, false))
                val start = word.indexOfFirst { !isSpace(it) }
                cur = if (start < 0) ArrayList() else ArrayList(word.subList(start, word.size))
                curW = width(cur)
            } else {
                cur.addAll(word)
                curW += w
            }
            word = ArrayList()
        }
        for (it in p.items) {
            if (isSpace(it) && word.isNotEmpty() && !isSpace(word.last())) flushWord()
            word.add(it)
        }
        flushWord()
        lines.add(OutLine(cur, true))
    }

    // Per-line glyph offsets from the line start: original positions while the glyphs match the original line,
    // natural advances after the first difference.
    val placed = lines.mapIndexed { k, line ->
        val orig = origLines.getOrNull(k)
        val offsets = DoubleArray(line.items.size)
        var matched = 0
        for (i in line.items.indices) {
            val it = line.items[i]
            val og = orig?.glyphs?.getOrNull(i)
            if (matched == i && og != null && sameGlyph(it, og)) {
                offsets[i] = og.x - orig.x0
                matched++
            } else offsets[i] = if (i == 0) 0.0 else offsets[i - 1] + advance(line.items[i - 1])
        }
        val last = line.items.size - 1
        val w = if (last >= 0) offsets[last] + advance(line.items[last]) else 0.0
        val exact = orig != null && matched == line.items.size && matched == orig.glyphs.size
        Placed(line.items, line.paragraphEnd, offsets, w, exact)
    }

    var scale = 1.0
    var heightLimited = false
    if (mode == "shrink") {
        val maxW = placed.maxOf { it.width }
        if (maxW > boxW) scale = boxW / maxW
        val textH = ((font.ascent - font.descent) / 1000) * fs
        val avail = (n0 - 1) * origPitch + textH
        val need = (placed.size - 1) * pitch + textH
        if (need > avail && avail / need < scale) {
            scale = avail / need
            heightLimited = true
        }
        if (scale < 0.25) {
            scale = 0.25
            warnings.add("Text was shrunk to 25% and still overflows the original box")
        }
    }

    if (align == "justify" && scale == 1.0) {
        for (l in placed) {
            if (l.paragraphEnd || (l.exact && !realign)) continue
            val spaces = l.items.indices.filter { i -> isSpace(l.items[i]) && i > 0 }
            val extra = boxW - l.width
            if (spaces.isEmpty() || extra <= 0) continue
            val per = extra / spaces.size
            var add = 0.0
            for (i in l.items.indices) {
                l.offsets[i] += add
                if (i in spaces) add += per
            }
            l.width = boxW
        }
    }

    val asc = (font.ascent / 1000) * fs
    val desc = (font.descent / 1000) * fs
    // Width-only shrinking keeps the first baseline; shrinking for height keeps the top edge.
    val firstBaseline = if (heightLimited) origLines[0].y + asc - asc * scale else origLines[0].y
    fun baseline(k: Int): Double = when {
        scale == 1.0 && style.lineSpacing != null -> origLines[0].y - k * pitch
        scale == 1.0 -> if (k < n0) origLines[k].y else origLines[n0 - 1].y - (k - n0 + 1) * pitch
        else -> firstBaseline - k * pitch * scale
    }
    val sfs = fs * scale

    val body = ArrayList<String>()
    val paths = ArrayList<String>()
    val corners = ArrayList<DoubleArray>()
    var curFont = 0
    fun tf(f: Int) {
        if (f == curFont) return
        body.add("${serializeOperand(Operand.Name(enc.fontKeys[f]))} ${fmt(sfs)} Tf")
        curFont = f
    }
    val render = st.render % 4
    if (st.render >= 4) warnings.add("Clipping text render modes are not reproduced for emulated glyphs")
    val fillOps = style.fill ?: if (r0.fill.ops.isNotEmpty()) r0.fill.ops else listOf("0 g")
    fun paint(stroke: Double) = when {
        render == 1.0 -> "S"
        render == 2.0 -> "B"
        stroke > 0 -> "${strokeFromFill(fillOps).joinToString(" ")} ${fmt(stroke)} w 1 j B"
        else -> "f"
    }

    class Seg(val font: Int, val start: Double, var pos: Double, val parts: ArrayList<String> = ArrayList(), var pending: ArrayList<Int> = ArrayList())

    placed.forEachIndexed { k, l ->
        val w = l.width * scale
        val orig = if (scale == 1.0 && !realign) origLines.getOrNull(k) else null
        val lx0 = orig?.x0 ?: left
        val lx1 = orig?.x1 ?: if (realign) left + boxW else right
        var x = lx0
        if (!l.exact || realign) {
            if (align == "right") x = lx1 - w
            else if (align == "center") x = (lx0 + lx1) / 2 - w / 2
        }
        val y = baseline(k)
        corners.add(apply(frame, x, y + desc * scale))
        corners.add(apply(frame, x + w, y + asc * scale))
        fun at(off: Double, dy: Double = 0.0) = mul(translate(x + off, y + dy), r0.tm).joinToString(" ") { fmt(it) } + " Tm"
        // A segment is one TJ in one font; the line's first segment starts at the line origin.
        var seg: Seg? = null
        var first = true
        fun flushPending() {
            val s = seg ?: return
            if (s.pending.isNotEmpty()) s.parts.add(hex(s.pending.toIntArray()))
            s.pending = ArrayList()
        }
        fun flushSeg() {
            val s = seg ?: return
            flushPending()
            tf(s.font)
            body.add("${at(s.start)} [${s.parts.joinToString(" ")}] TJ")
            seg = null
        }
        l.items.forEachIndexed { i, it ->
            val want = l.offsets[i] * scale
            if (it is EncodedItem.Glyph) {
                if (seg != null && seg!!.font != it.font) flushSeg()
                if (seg == null) {
                    val s0 = if (first) 0.0 else want
                    seg = Seg(it.font, s0, s0)
                    first = false
                }
                val s = seg!!
                val diff = want - s.pos
                if (Math.abs(diff) > 1e-4) {
                    flushPending()
                    s.parts.add(fmt((-diff * 1000) / (sfs * th)))
                }
                for (b in it.bytes) s.pending.add(b)
                s.pos = want + rendered(it) * scale
                if (it.font == 0) glyphs.original++ else glyphs.substitute++
                return@forEachIndexed
            }
            if (it !is EncodedItem.Emulated) return@forEachIndexed
            when (it.source) { "original" -> glyphs.original++; "composed" -> glyphs.composed++; else -> glyphs.fallback++ }
            val g = sfs / 1000
            val texts = it.parts.filterIsInstance<GlyphPart.Text>()
            if (texts.isNotEmpty()) {
                // Original glyphs placed as parts of a composed character: ActualText makes them extract as the character.
                flushSeg()
                body.add("/Span <</ActualText ${utf16Hex(it.ch)}>> BDC")
                for (p in texts) {
                    tf(p.font)
                    body.add("${at(want + p.dx * g * th, p.dy * g)} ${hex(p.bytes)} Tj")
                }
                body.add("EMC")
            }
            for (p in it.parts) {
                if (p !is GlyphPart.Path || render == 3.0) continue
                val m = mul(doubleArrayOf(p.sx * g * th, 0.0, 0.0, p.sy * g, p.dx * g * th, p.dy * g + st.rise * scale), mul(translate(x + want, y), r0.tm))
                paths.add("q ${m.joinToString(" ") { v -> fmt(v) }} cm ${pathOps(p.path)} ${paint(p.stroke)} Q")
            }
            if (texts.isEmpty()) {
                // Invisible (3 Tr) copy in a Unicode font, stretched to the emulated advance, kept in reading order so
                // extraction and selection see the character where it is drawn.
                val layer = enc.layer
                val lg = layer?.glyph?.invoke(it.ch)
                if (lg != null && lg.width > 0 && layer != null) {
                    flushSeg()
                    tf(layer.font)
                    body.add("3 Tr ${fmt((100 * advance(it) * scale) / ((lg.width / 1000) * sfs))} Tz ${at(want)} ${hex(lg.bytes)} Tj ${js(st.render)} Tr ${fmt(th * 100)} Tz")
                } else if (render != 3.0) warnings.add("Emulated \"${it.ch}\" has no invisible text layer, so it isn't searchable")
            }
        }
        flushSeg()
    }

    val stroke = if (st.render in listOf(1.0, 2.0, 5.0, 6.0)) r0.stroke.ops else emptyList()
    val content = (listOf("q", "BT") + fillOps + stroke + listOf(
        "${serializeOperand(Operand.Name(st.fontKey))} ${fmt(sfs)} Tf",
        "${fmt(st.charSpacing * scale)} Tc ${fmt(st.wordSpacing * scale)} Tw ${fmt(th * 100)} Tz ${fmt(st.rise * scale)} Ts ${js(st.render)} Tr",
    ) + body + listOf("ET") + paths + listOf("Q")).joinToString("\n")

    if (scale == 1.0 && placed.size > n0) warnings.add("Text needs ${placed.size} lines; the original box had $n0, so it extends below it")
    return BoxLayout(content, if (corners.isNotEmpty()) rectFromPoints(corners) else box.bbox, glyphs, emptyList(), null, warnings.distinct())
}
