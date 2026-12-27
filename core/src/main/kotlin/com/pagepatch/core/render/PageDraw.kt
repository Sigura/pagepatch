package com.pagepatch.core.render

import com.pagepatch.core.IDENTITY
import com.pagepatch.core.Matrix
import com.pagepatch.core.content.ContentOp
import com.pagepatch.core.content.Operand
import com.pagepatch.core.content.parseContent
import com.pagepatch.core.edit.ImageDecoder
import com.pagepatch.core.edit.programGid
import com.pagepatch.core.fonts.FontLookup
import com.pagepatch.core.fonts.FontRequest
import com.pagepatch.core.fonts.FontSource
import com.pagepatch.core.fonts.GlyphProgram
import com.pagepatch.core.fonts.PdfFont
import com.pagepatch.core.fonts.SfntGlyphProgram
import com.pagepatch.core.model.FontCache
import com.pagepatch.core.model.pageContentBytes
import com.pagepatch.core.mul
import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.getArray
import com.pagepatch.core.pdf.getDict
import com.pagepatch.core.pdf.getNum
import com.pagepatch.core.pdf.numbers
import com.pagepatch.core.pdf.streamBytes
import com.pagepatch.core.viewer.normalizedRotation

private const val MAX_FORM_DEPTH = 12

private class TextState(
    var font: PdfFont? = null,
    var size: Double = 0.0,
    var charSpacing: Double = 0.0,
    var wordSpacing: Double = 0.0,
    var hScale: Double = 1.0,
    var leading: Double = 0.0,
    var rise: Double = 0.0,
    var mode: Int = 0,
) {
    fun copy() = TextState(font, size, charSpacing, wordSpacing, hScale, leading, rise, mode)
}

private class GState(
    var ctm: Matrix = IDENTITY,
    var fillCs: ColorSpace = ColorSpace.Gray,
    var fill: DoubleArray = doubleArrayOf(0.0),
    var strokeCs: ColorSpace = ColorSpace.Gray,
    var stroke: DoubleArray = doubleArrayOf(0.0),
    var fillAlpha: Double = 1.0,
    var strokeAlpha: Double = 1.0,
    var lineWidth: Double = 1.0,
    var cap: Int = 0,
    var join: Int = 0,
    var miter: Double = 10.0,
    var dash: DoubleArray = DoubleArray(0),
    var phase: Double = 0.0,
    var text: TextState = TextState(),
) {
    fun copy() = GState(ctm, fillCs, fill, strokeCs, stroke, fillAlpha, strokeAlpha, lineWidth, cap, join, miter, dash, phase, text.copy())
}

private fun withAlpha(rgb: Int, alpha: Double): Int = (rgb and 0xffffff) or ((alpha.coerceIn(0.0, 1.0) * 255 + 0.5).toInt() shl 24)

private fun num(o: Operand?): Double = (o as? Operand.Num)?.v ?: 0.0
private fun name(o: Operand?): String? = (o as? Operand.Name)?.v

/**
 * Reads a page into drawing commands, as pdf.js's evaluator does for its canvas. Draws paths, clips, text from
 * embedded fonts (or a face from `fonts` for fonts that aren't embedded), images, form XObjects and annotation
 * appearances. Left out for now, each with a warning: shadings and patterns, soft masks, blend modes, Type3 fonts,
 * JPX, JBIG2 and CCITT images.
 */
class PageDrawer(private val doc: PdfDocument, fontSource: FontSource?, private val decoder: ImageDecoder?) {
    private val fontCache = FontCache()
    private val lookup = fontSource?.let { FontLookup(it) }
    private val substitutes = java.util.IdentityHashMap<PdfFont, GlyphProgram?>()
    private val glyphPaths = java.util.IdentityHashMap<GlyphProgram, HashMap<Int, DrawPath>>()

    fun draw(pageIndex: Int, checkCancel: () -> Unit = {}): PageDrawing {
        val page = doc.page(pageIndex)
        val cb = page.cropBox()
        val view = doubleArrayOf(cb[0], cb[1], cb[0] + cb[2], cb[1] + cb[3])
        val run = Run(checkCancel)
        val resources = page.node.resources()
        try {
            run.content(parseContent(pageContentBytes(page)).ops, resources, GState(), 0)
            run.annotations(page.node.lookup("Annots") as? PdfArray)
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (e: RuntimeException) {
            if (e is java.util.concurrent.CancellationException) throw e
            // A broken object or stream ends the page here; what was drawn before stays.
            run.warn("page drawing stopped: ${e.message}")
        }
        return PageDrawing(run.out, view, normalizedRotation(page.rotation()), run.warnings.toList())
    }

    /** The glyph's outline, empty with a warning when the program can't give it (CFF2 in OpenType, a broken glyf). */
    private fun glyphPath(program: GlyphProgram, gid: Int, warn: (String) -> Unit): DrawPath = glyphPaths.getOrPut(program) { HashMap() }.getOrPut(gid) {
        val cmds = try {
            program.path(gid)
        } catch (e: UnsupportedOperationException) {
            warn("CFF2 outlines in OpenType fonts are not drawn yet")
            emptyList()
        } catch (e: IndexOutOfBoundsException) {
            warn("a glyph outline is broken: ${e.message}")
            emptyList()
        }
        val b = PathBuilder()
        for (c in cmds) when (c.op) {
            'M' -> b.moveTo(c.p[0], c.p[1])
            'L' -> b.lineTo(c.p[0], c.p[1])
            'C' -> b.curveTo(c.p[0], c.p[1], c.p[2], c.p[3], c.p[4], c.p[5])
            'Z' -> b.close()
        }
        b.build()
    }

    /** A face from the font source for a font that isn't embedded (or whose program can't be read). */
    private fun substitute(font: PdfFont, sample: String): GlyphProgram? = synchronized(substitutes) {
        if (substitutes.containsKey(font)) return substitutes[font]
        val l = lookup
        val program = if (l == null) null else {
            val bold = font.fontWeight >= 600 || Regex("bold|black|heavy", RegexOption.IGNORE_CASE).containsMatchIn(font.cleanName)
            val req = FontRequest(font.cleanName.substringBefore(','), bold, font.isItalic, font.isSerif, font.isFixedPitch)
            val face = l.findSubstitute(req)?.let { l.loadFace(it.first) } ?: l.findFallback(req, sample.ifEmpty { "a" })
            // Core reads TrueType and CFF outlines; a CFF2 (variable) face would draw nothing.
            face?.takeIf { it.font.has("glyf") || it.font.has("CFF ") }?.let { SfntGlyphProgram(if (it.font.has("glyf")) "TrueType" else "OpenType", it.font) }
        }
        substitutes[font] = program
        program
    }

    private inner class Run(private val checkCancel: () -> Unit) {
        val out = ArrayList<DrawCommand>()
        val warnings = LinkedHashSet<String>()
        private val images = ImageReader(doc.context, decoder) { warn(it) }
        private val formsOnStack = java.util.IdentityHashMap<PdfObject, Boolean>()
        private var opCount = 0

        fun warn(s: String) { if (warnings.size < 50) warnings.add(s) }

        private fun fillArgb(gs: GState) = withAlpha(gs.fillCs.toRgb(gs.fill), gs.fillAlpha)
        private fun strokeArgb(gs: GState) = withAlpha(gs.strokeCs.toRgb(gs.stroke), gs.strokeAlpha)
        private fun style(gs: GState) = StrokeStyle(gs.lineWidth, gs.cap, gs.join, gs.miter, gs.dash, gs.phase)
        private fun skipsFill(gs: GState) = gs.fillCs is ColorSpace.Pattern || (gs.fillCs as? ColorSpace.Tinted)?.none == true
        private fun skipsStroke(gs: GState) = gs.strokeCs is ColorSpace.Pattern || (gs.strokeCs as? ColorSpace.Tinted)?.none == true

        fun content(ops: List<ContentOp>, resources: PdfDict?, start: GState, depth: Int) {
            val stack = ArrayList<GState>()
            var gs = start
            val path = PathBuilder()
            var clip: Boolean? = null
            var tm: Matrix = IDENTITY
            var tlm: Matrix = IDENTITY
            var textClip: PathBuilder? = null
            var saves = 0
            val colorSpaces = getDict(resources, "ColorSpace")

            fun paint(fill: Boolean, stroke: Boolean, evenOdd: Boolean, close: Boolean) {
                if (close) path.close()
                if (!path.isEmpty) {
                    val p = path.build()
                    if (fill && !skipsFill(gs)) out.add(DrawCommand.Fill(p, evenOdd, fillArgb(gs), gs.ctm))
                    else if (fill) warn("pattern fills are not drawn yet")
                    if (stroke && !skipsStroke(gs)) out.add(DrawCommand.Stroke(p, style(gs), strokeArgb(gs), gs.ctm))
                    else if (stroke) warn("pattern strokes are not drawn yet")
                }
                clip?.let { eo -> out.add(DrawCommand.Clip(path.build(), eo, gs.ctm)) }
                clip = null
                path.clear()
            }

            fun setColor(fill: Boolean, operands: List<Operand>) {
                val cs = if (fill) gs.fillCs else gs.strokeCs
                if (cs is ColorSpace.Pattern) {
                    if (operands.lastOrNull() is Operand.Name) warn("pattern fills are not drawn yet")
                    return
                }
                val v = DoubleArray(cs.comps) { num(operands.getOrNull(it)) }
                if (fill) gs.fill = v else gs.stroke = v
            }

            fun setSpace(fill: Boolean, n: String?) {
                val cs = n?.let { ColorSpace.device(it) ?: if (it == "Pattern") ColorSpace.Pattern(null) else ColorSpace.parse(colorSpaces?.lookup(it), colorSpaces) }
                    ?: run { warn("colour space /$n not found"); ColorSpace.Gray }
                if (fill) { gs.fillCs = cs; gs.fill = cs.initial() } else { gs.strokeCs = cs; gs.stroke = cs.initial() }
            }

            fun showText(bytes: ByteArray) {
                val t = gs.text
                val font = t.font ?: run { warn("text without a font"); return }
                if (font.isType3) { warn("Type3 fonts are not drawn yet"); advanceOnly(font, bytes, t, tm).also { tm = it }; return }
                if (font.vertical) warn("vertical text is drawn horizontally")
                val glyphs = font.decode(bytes)
                val embedded = try {
                    font.program().program
                } catch (e: UnsupportedOperationException) {
                    warn("${font.cleanName}: ${e.message}")
                    null
                }
                val program = embedded ?: substitute(font, glyphs.joinToString("") { it.unicode })
                if (program == null) warn("font ${font.cleanName} is not embedded and no substitute was found")
                val userPath = PathBuilder()
                for (g in glyphs) {
                    if (program != null && t.mode != 3) {
                        val gid = if (embedded != null) programGid(font, program, g.code) else font.unicodeOf(g.code)?.let { program.gidForUnicode(it.substring(0, Character.charCount(it.codePointAt(0)))) }
                        if (gid != null && gid >= 0 && gid < program.numGlyphs) {
                            val p = glyphPath(program, gid) { warn(it) }
                            if (!p.isEmpty) {
                                val glyphToUser = mul(doubleArrayOf(t.size * t.hScale * 0.001, 0.0, 0.0, t.size * 0.001, 0.0, t.rise), tm)
                                userPath.append(p, glyphToUser)
                            }
                        }
                    }
                    val tx = (g.width / 1000 * t.size + t.charSpacing + (if (g.isWordSpace) t.wordSpacing else 0.0)) * t.hScale
                    tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, tx, 0.0), tm)
                }
                if (userPath.isEmpty) return
                val p = userPath.build()
                val mode = t.mode
                if (mode == 0 || mode == 2 || mode == 4 || mode == 6) {
                    if (!skipsFill(gs)) out.add(DrawCommand.Fill(p, false, fillArgb(gs), gs.ctm)) else warn("pattern fills are not drawn yet")
                }
                if (mode == 1 || mode == 2 || mode == 5 || mode == 6) {
                    if (!skipsStroke(gs)) out.add(DrawCommand.Stroke(p, style(gs), strokeArgb(gs), gs.ctm))
                }
                if (mode >= 4) (textClip ?: PathBuilder().also { textClip = it }).append(p, gs.ctm)
            }

            for (op in ops) {
                if (++opCount and 255 == 0) checkCancel()
                val a = op.operands
                when (op.op) {
                    "q" -> { stack.add(gs); gs = gs.copy(); out.add(DrawCommand.Save); saves++ }
                    "Q" -> if (stack.isNotEmpty()) { gs = stack.removeAt(stack.size - 1); out.add(DrawCommand.Restore); saves-- }
                    "cm" -> if (a.size >= 6) gs.ctm = mul(DoubleArray(6) { num(a[it]) }, gs.ctm)
                    "w" -> gs.lineWidth = num(a.getOrNull(0))
                    "J" -> gs.cap = num(a.getOrNull(0)).toInt().coerceIn(0, 2)
                    "j" -> gs.join = num(a.getOrNull(0)).toInt().coerceIn(0, 2)
                    "M" -> gs.miter = num(a.getOrNull(0))
                    "d" -> {
                        gs.dash = (a.getOrNull(0) as? Operand.Arr)?.v?.map { num(it) }?.toDoubleArray() ?: DoubleArray(0)
                        gs.phase = num(a.getOrNull(1))
                    }
                    "gs" -> extGState(getDict(getDict(resources, "ExtGState"), name(a.getOrNull(0)) ?: ""), gs)
                    "m" -> path.moveTo(num(a.getOrNull(0)), num(a.getOrNull(1)))
                    "l" -> path.lineTo(num(a.getOrNull(0)), num(a.getOrNull(1)))
                    "c" -> if (a.size >= 6) path.curveTo(num(a[0]), num(a[1]), num(a[2]), num(a[3]), num(a[4]), num(a[5]))
                    "v" -> if (a.size >= 4) path.curveTo(path.lastX, path.lastY, num(a[0]), num(a[1]), num(a[2]), num(a[3]))
                    "y" -> if (a.size >= 4) path.curveTo(num(a[0]), num(a[1]), num(a[2]), num(a[3]), num(a[2]), num(a[3]))
                    "h" -> path.close()
                    "re" -> if (a.size >= 4) path.rect(num(a[0]), num(a[1]), num(a[2]), num(a[3]))
                    "S" -> paint(fill = false, stroke = true, evenOdd = false, close = false)
                    "s" -> paint(fill = false, stroke = true, evenOdd = false, close = true)
                    "f", "F" -> paint(fill = true, stroke = false, evenOdd = false, close = false)
                    "f*" -> paint(fill = true, stroke = false, evenOdd = true, close = false)
                    "B" -> paint(fill = true, stroke = true, evenOdd = false, close = false)
                    "B*" -> paint(fill = true, stroke = true, evenOdd = true, close = false)
                    "b" -> paint(fill = true, stroke = true, evenOdd = false, close = true)
                    "b*" -> paint(fill = true, stroke = true, evenOdd = true, close = true)
                    "n" -> paint(fill = false, stroke = false, evenOdd = false, close = false)
                    "W" -> clip = false
                    "W*" -> clip = true
                    "CS" -> setSpace(false, name(a.getOrNull(0)))
                    "cs" -> setSpace(true, name(a.getOrNull(0)))
                    "SC", "SCN" -> setColor(false, a)
                    "sc", "scn" -> setColor(true, a)
                    "G" -> { gs.strokeCs = ColorSpace.Gray; setColor(false, a) }
                    "g" -> { gs.fillCs = ColorSpace.Gray; setColor(true, a) }
                    "RG" -> { gs.strokeCs = ColorSpace.Rgb; setColor(false, a) }
                    "rg" -> { gs.fillCs = ColorSpace.Rgb; setColor(true, a) }
                    "K" -> { gs.strokeCs = ColorSpace.Cmyk; setColor(false, a) }
                    "k" -> { gs.fillCs = ColorSpace.Cmyk; setColor(true, a) }
                    "BT" -> { tm = IDENTITY; tlm = IDENTITY; textClip = null }
                    "ET" -> textClip?.let { out.add(DrawCommand.Clip(it.build(), false, IDENTITY)); textClip = null }
                    "Tc" -> gs.text.charSpacing = num(a.getOrNull(0))
                    "Tw" -> gs.text.wordSpacing = num(a.getOrNull(0))
                    "Tz" -> gs.text.hScale = num(a.getOrNull(0)) / 100
                    "TL" -> gs.text.leading = num(a.getOrNull(0))
                    "Ts" -> gs.text.rise = num(a.getOrNull(0))
                    "Tr" -> gs.text.mode = num(a.getOrNull(0)).toInt().coerceIn(0, 7)
                    "Tf" -> {
                        val key = name(a.getOrNull(0)) ?: ""
                        val fonts = getDict(resources, "Font")
                        val dict = fonts?.lookup(key) as? PdfDict
                        gs.text.font = dict?.let { fontCache.get(it, fonts.get(key) as? PdfRef) }
                        if (dict == null) warn("font /$key not found")
                        gs.text.size = num(a.getOrNull(1))
                    }
                    "Td" -> { tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, num(a.getOrNull(0)), num(a.getOrNull(1))), tlm); tm = tlm }
                    "TD" -> {
                        gs.text.leading = -num(a.getOrNull(1))
                        tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, num(a.getOrNull(0)), num(a.getOrNull(1))), tlm); tm = tlm
                    }
                    "Tm" -> if (a.size >= 6) { tlm = DoubleArray(6) { num(a[it]) }; tm = tlm }
                    "T*" -> { tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -gs.text.leading), tlm); tm = tlm }
                    "Tj" -> (a.getOrNull(0) as? Operand.Str)?.let { showText(it.v) }
                    "'" -> {
                        tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -gs.text.leading), tlm); tm = tlm
                        (a.getOrNull(0) as? Operand.Str)?.let { showText(it.v) }
                    }
                    "\"" -> {
                        gs.text.wordSpacing = num(a.getOrNull(0)); gs.text.charSpacing = num(a.getOrNull(1))
                        tlm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -gs.text.leading), tlm); tm = tlm
                        (a.getOrNull(2) as? Operand.Str)?.let { showText(it.v) }
                    }
                    "TJ" -> (a.getOrNull(0) as? Operand.Arr)?.v?.forEach { e ->
                        when (e) {
                            is Operand.Str -> showText(e.v)
                            is Operand.Num -> {
                                val tx = -e.v / 1000 * gs.text.size * gs.text.hScale
                                tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, tx, 0.0), tm)
                            }
                            else -> {}
                        }
                    }
                    "Do" -> {
                        val key = name(a.getOrNull(0)) ?: ""
                        val xo = getDict(resources, "XObject")?.lookup(key) as? PdfRawStream
                        if (xo == null) warn("XObject /$key not found") else xobject(xo, resources, gs, depth)
                    }
                    "BI" -> {
                        val data = op.inlineData ?: continue
                        image(inlineImageStream(doc.context, a.getOrNull(0), data), colorSpaces, gs)
                    }
                    "sh" -> warn("shadings are not drawn yet")
                    "d0", "d1", "MP", "DP", "BMC", "BDC", "EMC", "BX", "EX", "ri", "i" -> {}
                }
            }
            repeat(saves) { out.add(DrawCommand.Restore) }
        }

        private fun advanceOnly(font: PdfFont, bytes: ByteArray, t: TextState, start: Matrix): Matrix {
            var tm = start
            for (g in font.decode(bytes)) {
                val tx = (g.width / 1000 * t.size + t.charSpacing + (if (g.isWordSpace) t.wordSpacing else 0.0)) * t.hScale
                tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, tx, 0.0), tm)
            }
            return tm
        }

        private fun extGState(d: PdfDict?, gs: GState) {
            d ?: return
            (d.lookup("LW") as? PdfNumber)?.let { gs.lineWidth = it.value }
            (d.lookup("LC") as? PdfNumber)?.let { gs.cap = it.value.toInt().coerceIn(0, 2) }
            (d.lookup("LJ") as? PdfNumber)?.let { gs.join = it.value.toInt().coerceIn(0, 2) }
            (d.lookup("ML") as? PdfNumber)?.let { gs.miter = it.value }
            (d.lookup("CA") as? PdfNumber)?.let { gs.strokeAlpha = it.value }
            (d.lookup("ca") as? PdfNumber)?.let { gs.fillAlpha = it.value }
            (d.lookup("D") as? PdfArray)?.let { arr ->
                gs.dash = numbers(arr.lookup(0) as? PdfArray)
                gs.phase = (arr.lookup(1) as? PdfNumber)?.value ?: 0.0
            }
            (d.lookup("Font") as? PdfArray)?.let { arr ->
                (arr.lookup(0) as? PdfDict)?.let { gs.text.font = fontCache.get(it, arr.get(0) as? PdfRef) }
                (arr.lookup(1) as? PdfNumber)?.let { gs.text.size = it.value }
            }
            val smask = d.lookup("SMask")
            if (smask != null && (smask as? PdfName)?.decodeText() != "None") warn("soft masks are not drawn yet")
            val bm = d.lookup("BM").let { (it as? PdfName)?.decodeText() ?: ((it as? PdfArray)?.lookup(0) as? PdfName)?.decodeText() }
            if (bm != null && bm != "Normal" && bm != "Compatible") warn("blend mode $bm is drawn as Normal")
        }

        private fun image(s: PdfRawStream, colorSpaces: PdfDict?, gs: GState) {
            val px = images.read(s, colorSpaces, fillArgb(gs)) ?: return
            val alpha = gs.fillAlpha
            val pixels = if (alpha >= 1.0) px.argb else IntArray(px.argb.size) { i ->
                val c = px.argb[i]
                (c and 0xffffff) or (((c ushr 24) * alpha + 0.5).toInt() shl 24)
            }
            val toUnit = doubleArrayOf(1.0 / px.width, 0.0, 0.0, -1.0 / px.height, 0.0, 1.0)
            val smooth = (s.dict.lookup("Interpolate") as? com.pagepatch.core.pdf.PdfBool)?.value == true || px.width * px.height > 64
            out.add(DrawCommand.Image(px.width, px.height, pixels, mul(toUnit, gs.ctm), smooth))
        }

        private fun xobject(xo: PdfRawStream, resources: PdfDict?, gs: GState, depth: Int) {
            when ((xo.dict.lookup("Subtype") as? PdfName)?.decodeText()) {
                "Image" -> image(xo, getDict(resources, "ColorSpace"), gs)
                "Form" -> form(xo, getDict(xo.dict, "Resources") ?: resources, gs, IDENTITY, depth)
                "PS" -> {}
                else -> warn("XObject of unknown type")
            }
        }

        /** A form XObject or appearance: its /Matrix, then `extra`, clipped to its /BBox. */
        private fun form(xo: PdfRawStream, resources: PdfDict?, gs: GState, extra: Matrix, depth: Int) {
            if (depth >= MAX_FORM_DEPTH || formsOnStack.containsKey(xo)) { warn("form XObjects nest too deep"); return }
            val bytes = try { streamBytes(xo) } catch (e: RuntimeException) { warn("a form XObject could not be read: ${e.message}"); return }
            formsOnStack[xo] = true
            try {
                val inner = gs.copy()
                val m = numbers(getArray(xo.dict, "Matrix")).takeIf { it.size == 6 } ?: IDENTITY
                inner.ctm = mul(mul(m, extra), gs.ctm)
                out.add(DrawCommand.Save)
                val bbox = numbers(getArray(xo.dict, "BBox"))
                if (bbox.size == 4) {
                    val b = PathBuilder()
                    b.rect(minOf(bbox[0], bbox[2]), minOf(bbox[1], bbox[3]), Math.abs(bbox[2] - bbox[0]), Math.abs(bbox[3] - bbox[1]))
                    out.add(DrawCommand.Clip(b.build(), false, inner.ctm))
                }
                if (xo.dict.has(PdfName.of("Group"))) {
                    val g = getDict(xo.dict, "Group")
                    if (g != null && (inner.fillAlpha < 1 || inner.strokeAlpha < 1)) warn("transparency groups are drawn without their group alpha")
                }
                // Inside a form the alpha and colours carry on, as the spec says for the graphics state at Do.
                content(parseContent(bytes).ops, resources, inner, depth + 1)
                out.add(DrawCommand.Restore)
            } finally {
                formsOnStack.remove(xo)
            }
        }

        fun annotations(annots: PdfArray?) {
            annots ?: return
            for (i in 0 until annots.size()) {
                val annot = annots.lookup(i) as? PdfDict ?: continue
                val flags = getNum(annot, "F", 0.0).toInt()
                if (flags and 2 != 0 || flags and 32 != 0) continue
                val rect = numbers(getArray(annot, "Rect")).takeIf { it.size == 4 } ?: continue
                val ap = getDict(annot, "AP") ?: continue
                val normal = ap.lookup("N")
                val stream = when (normal) {
                    is PdfRawStream -> normal
                    is PdfDict -> (annot.lookup("AS") as? PdfName)?.let { normal.lookup(it.decodeText()) as? PdfRawStream }
                    else -> null
                } ?: continue
                val bbox = numbers(getArray(stream.dict, "BBox")).takeIf { it.size == 4 } ?: continue
                val m = numbers(getArray(stream.dict, "Matrix")).takeIf { it.size == 6 } ?: IDENTITY
                // The appearance's box, mapped by its matrix, is fitted to the annotation's rectangle (spec 12.5.5).
                val corners = listOf(bbox[0] to bbox[1], bbox[2] to bbox[1], bbox[2] to bbox[3], bbox[0] to bbox[3]).map { (x, y) ->
                    doubleArrayOf(x * m[0] + y * m[2] + m[4], x * m[1] + y * m[3] + m[5])
                }
                val bx0 = corners.minOf { it[0] }; val bx1 = corners.maxOf { it[0] }
                val by0 = corners.minOf { it[1] }; val by1 = corners.maxOf { it[1] }
                val rx0 = minOf(rect[0], rect[2]); val rx1 = maxOf(rect[0], rect[2])
                val ry0 = minOf(rect[1], rect[3]); val ry1 = maxOf(rect[1], rect[3])
                val sx = if (bx1 > bx0) (rx1 - rx0) / (bx1 - bx0) else 1.0
                val sy = if (by1 > by0) (ry1 - ry0) / (by1 - by0) else 1.0
                val fit = doubleArrayOf(sx, 0.0, 0.0, sy, rx0 - bx0 * sx, ry0 - by0 * sy)
                form(stream, getDict(stream.dict, "Resources"), GState(), fit, 0)
            }
        }
    }
}

/** One page with a new drawer; keep a [PageDrawer] instead to share its font caches between pages. */
fun drawPage(doc: PdfDocument, pageIndex: Int, fonts: FontSource?, decoder: ImageDecoder?, checkCancel: () -> Unit = {}): PageDrawing =
    PageDrawer(doc, fonts, decoder).draw(pageIndex, checkCancel)
