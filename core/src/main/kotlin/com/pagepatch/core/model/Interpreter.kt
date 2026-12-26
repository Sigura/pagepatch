package com.pagepatch.core.model

import com.pagepatch.core.Color
import com.pagepatch.core.IDENTITY
import com.pagepatch.core.Matrix
import com.pagepatch.core.Rect
import com.pagepatch.core.apply
import com.pagepatch.core.content.ContentOp
import com.pagepatch.core.content.Operand
import com.pagepatch.core.content.ParsedContent
import com.pagepatch.core.content.parseContent
import com.pagepatch.core.content.serializeOp
import com.pagepatch.core.fonts.DecodedGlyph
import com.pagepatch.core.fonts.PdfFont
import com.pagepatch.core.jsAtan2
import com.pagepatch.core.jsHypot
import com.pagepatch.core.mul
import com.pagepatch.core.pdf.JsNumber
import com.pagepatch.core.pdf.PdfContext
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfRef
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.getArray
import com.pagepatch.core.pdf.getDict
import com.pagepatch.core.pdf.getName
import com.pagepatch.core.pdf.numbers
import com.pagepatch.core.pdf.streamBytes
import com.pagepatch.core.rectFromPoints
import com.pagepatch.core.translate
import java.util.IdentityHashMap

/** Port of model/interpreter.ts. */
class ColorState(space: String, values: List<Double>, val ops: List<String>) : Color(space, values)

data class TextState(
    var font: PdfFont?,
    var fontKey: String,
    var size: Double,
    var charSpacing: Double,
    var wordSpacing: Double,
    var hScale: Double,
    var leading: Double,
    var rise: Double,
    var render: Double,
)

private class GState(
    var ctm: Matrix,
    var fill: ColorState,
    var stroke: ColorState,
    var lineWidth: Double,
    var text: TextState,
) {
    /** `{ ...gs, text: { ...gs.text } }` */
    fun copy(ctm: Matrix = this.ctm) = GState(ctm, fill, stroke, lineWidth, text.copy())
}

class StreamInfo(
    val id: String,
    val content: ParsedContent,
    var resources: PdfDict?,
    /** The form XObject's reference; null for page contents. */
    val ref: PdfRef? = null,
    /** Number of times this form is painted on the page (shared forms make edits global). */
    var uses: Int,
)

class RunInternal(
    val id: String,
    val streamId: String,
    val opIndex: Int,
    val op: ContentOp,
    val btIndex: Int,
    var etIndex: Int,
    val text: String,
    val codes: List<DecodedGlyph>,
    /** Offsets (text space, along x) of each glyph start, after TJ adjustments. */
    val glyphX: List<Double>,
    /** Total advance in text space units (along x). */
    val advance: Double,
    val decodable: Boolean,
    val font: PdfFont,
    val state: TextState,
    val tm: Matrix,
    val tlm: Matrix,
    val ctm: Matrix,
    val fill: ColorState,
    val stroke: ColorState,
    val bbox: Rect,
    /** Baseline start and end in user space. */
    val origin: DoubleArray,
    val end: DoubleArray,
    /** Font size in user space (vertical scale of Tm×CTM × Tfs). */
    val userSize: Double,
    /** Baseline direction angle in radians. */
    val angle: Double,
)

data class Segment(val x0: Double, val y0: Double, val x1: Double, val y1: Double)

class PathItem(
    val streamId: String,
    val opStart: Int,
    val opEnd: Int,
    val segments: List<Segment>,
    val rects: List<Rect>,
    val curves: Boolean,
    /** stroke, fill, fillStroke or none. */
    val paint: String,
    val fill: ColorState,
    val stroke: ColorState,
    /** Line width in user space. */
    val lineWidth: Double,
    val ctm: Matrix,
    /** Paint order among paths and images. */
    val seq: Int,
)

/** `name`: resource name in its stream (null for an inline image); `ref`: the image XObject (null for a direct object). */
class ImageItem(
    val streamId: String,
    val opIndex: Int,
    val bbox: Rect,
    val ctm: Matrix,
    val seq: Int,
    val name: String? = null,
    val ref: PdfRef? = null,
)

class InterpretResult(
    val streams: LinkedHashMap<String, StreamInfo> = LinkedHashMap(),
    val runs: MutableList<RunInternal> = ArrayList(),
    val paths: MutableList<PathItem> = ArrayList(),
    val images: MutableList<ImageItem> = ArrayList(),
    val warnings: MutableList<String> = ArrayList(),
)

private fun blackValues(space: String): List<Double> = when (space) {
    "cmyk" -> listOf(0.0, 0.0, 0.0, 1.0)
    "rgb" -> listOf(0.0, 0.0, 0.0)
    else -> listOf(0.0)
}

class FontCache {
    private val cache = IdentityHashMap<PdfDict, PdfFont>()
    fun get(dict: PdfDict, ref: PdfRef? = null): PdfFont = cache.getOrPut(dict) { PdfFont(dict, ref) }
}

private fun numOf(o: Operand?): Double = (o as? Operand.Num)?.v ?: 0.0
private fun nameOf(o: Operand?): String = (o as? Operand.Name)?.v ?: ""

/** `checkCancel` is called every few hundred operators; it throws to cancel. */
fun interpretPage(
    ctx: PdfContext,
    pageIndex: Int,
    contentBytes: ByteArray,
    resources: PdfDict?,
    fonts: FontCache,
    checkCancel: () -> Unit = {},
): InterpretResult {
    val result = InterpretResult()
    val pageStream = StreamInfo("page:$pageIndex", parseContent(contentBytes), resources, uses = 1)
    result.streams[pageStream.id] = pageStream
    val initial = GState(
        IDENTITY, ColorState("gray", blackValues("gray"), emptyList()), ColorState("gray", blackValues("gray"), emptyList()), 1.0,
        TextState(null, "", 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0),
    )
    Interpreter(ctx, pageIndex, fonts, result, checkCancel).runStream(pageStream, initial, 0, HashSet())
    return result
}

private val CS_SUFFIX = Regex(" (cs|CS)$")

private fun csSpace(n: String): String = when (n) {
    "DeviceGray", "G" -> "gray"
    "DeviceRGB", "RGB" -> "rgb"
    "DeviceCMYK", "CMYK" -> "cmyk"
    else -> "other"
}

private class Interpreter(
    val ctx: PdfContext,
    val pageIndex: Int,
    val fonts: FontCache,
    val out: InterpretResult,
    val checkCancel: () -> Unit,
) {
    fun runStream(stream: StreamInfo, start: GState, depth: Int, active: MutableSet<String>) {
        val ops = stream.content.ops
        var gs = start.copy()
        val stack = ArrayList<GState>()
        var tm = IDENTITY
        var tlm = IDENTITY
        var btIndex = -1
        var openRuns = ArrayList<RunInternal>()
        var pathSegs = ArrayList<Segment>()
        var pathRects = ArrayList<Rect>()
        var pathCurves = false
        var pathStart = -1
        var cur = doubleArrayOf(0.0, 0.0)
        var subStart = doubleArrayOf(0.0, 0.0)

        fun fontFromResources(key: String): PdfFont? {
            val fontDict = getDict(stream.resources, "Font")
            val ref = fontDict?.get(key) as? PdfRef
            val d = fontDict?.lookup(key) as? PdfDict ?: return null
            return fonts.get(d, ref)
        }

        fun setColor(fill: Boolean, op: ContentOp, space: String? = null) {
            val prev = if (fill) gs.fill else gs.stroke
            val values = op.operands.filterIsInstance<Operand.Num>().map { it.v }
            var sp = space ?: prev.space
            if (space == null && (op.op == "sc" || op.op == "scn" || op.op == "SC" || op.op == "SCN")) {
                if (op.operands.any { it is Operand.Name }) sp = "other"
            }
            val opText = serializeOp(op.op, op.operands)
            val lower = op.op.lowercase()
            val colorOps = when {
                op.op == "cs" || op.op == "CS" -> listOf(opText)
                lower == "sc" || lower == "scn" -> prev.ops.filter { CS_SUFFIX.containsMatchIn(it) } + opText
                else -> listOf(opText)
            }
            val c = ColorState(sp, values, colorOps)
            if (fill) gs.fill = c else gs.stroke = c
        }

        fun flushPath(i: Int, paint: String) {
            if (pathSegs.isNotEmpty() || pathRects.isNotEmpty()) {
                val det = Math.sqrt(Math.abs(gs.ctm[0] * gs.ctm[3] - gs.ctm[1] * gs.ctm[2]))
                val scale = if (det == 0.0 || det.isNaN()) 1.0 else det
                out.paths.add(
                    PathItem(
                        stream.id, if (pathStart < 0) i else pathStart, i + 1, pathSegs, pathRects, pathCurves, paint,
                        gs.fill, gs.stroke, Math.max(gs.lineWidth, 0.0) * scale, gs.ctm, out.paths.size + out.images.size,
                    ),
                )
            }
            pathSegs = ArrayList()
            pathRects = ArrayList()
            pathCurves = false
            pathStart = -1
        }

        fun show(i: Int, op: ContentOp, items: List<Operand>) {
            val st = gs.text
            val font = st.font
            if (font == null) {
                out.warnings.add("Text shown without a font at ${stream.id} op $i")
                return
            }
            val startTm = tm
            val codes = ArrayList<DecodedGlyph>()
            val glyphX = ArrayList<Double>()
            val text = StringBuilder()
            var x = 0.0
            val fs = st.size
            val th = st.hScale
            for (item in items) {
                if (item is Operand.Num) {
                    x += (-item.v / 1000) * fs * th
                    if (item.v < -200 && text.isNotEmpty() && !text.endsWith(" ")) text.append(' ')
                    continue
                }
                if (item !is Operand.Str) continue
                for (g in font.decode(item.v)) {
                    glyphX.add(x)
                    codes.add(g)
                    text.append(g.unicode)
                    x += ((g.width / 1000) * fs + st.charSpacing + (if (g.isWordSpace) st.wordSpacing else 0.0)) * th
                }
            }
            tm = mul(translate(x, 0.0), tm)
            val trm = mul(startTm, gs.ctm)
            val desc = (font.descent / 1000) * fs + st.rise
            val asc = (font.ascent / 1000) * fs + st.rise
            val corners = listOf(apply(trm, 0.0, desc), apply(trm, x, desc), apply(trm, 0.0, asc), apply(trm, x, asc))
            val s = text.toString()
            val run = RunInternal(
                id = "p$pageIndex-${stream.id.replaceFirst(":", "")}-o$i",
                streamId = stream.id,
                opIndex = i,
                op = op,
                btIndex = btIndex,
                etIndex = -1,
                text = s,
                codes = codes,
                glyphX = glyphX,
                advance = x,
                decodable = !s.contains('\uFFFD') && !font.vertical && codes.isNotEmpty(),
                font = font,
                state = st.copy(),
                tm = startTm,
                tlm = tlm,
                ctm = gs.ctm,
                fill = gs.fill,
                stroke = gs.stroke,
                bbox = rectFromPoints(corners),
                origin = apply(trm, 0.0, st.rise),
                end = apply(trm, x, st.rise),
                userSize = jsHypot(trm[2], trm[3]) * fs,
                angle = jsAtan2(trm[1], trm[0]),
            )
            out.runs.add(run)
            openRuns.add(run)
        }

        fun unitSquare(): List<DoubleArray> =
            listOf(apply(gs.ctm, 0.0, 0.0), apply(gs.ctm, 1.0, 0.0), apply(gs.ctm, 0.0, 1.0), apply(gs.ctm, 1.0, 1.0))

        for (i in ops.indices) {
            if (i and 255 == 0) checkCancel()
            val op = ops[i]
            val a = op.operands
            when (op.op) {
                "q" -> stack.add(gs.copy())
                "Q" -> if (stack.isNotEmpty()) gs = stack.removeAt(stack.size - 1)
                "cm" -> gs.ctm = mul(doubleArrayOf(numOf(a.getOrNull(0)), numOf(a.getOrNull(1)), numOf(a.getOrNull(2)), numOf(a.getOrNull(3)), numOf(a.getOrNull(4)), numOf(a.getOrNull(5))), gs.ctm)
                "w" -> gs.lineWidth = numOf(a.getOrNull(0))
                "gs" -> {
                    val ext = getDict(getDict(stream.resources, "ExtGState"), nameOf(a.getOrNull(0)))
                    val lw = ext?.lookup("LW")
                    if (lw != null) {
                        // Number(lw.toString()) || lineWidth: only a non-zero number replaces it.
                        val v = if (lw is PdfNumber) JsNumber.number(lw.toString()) else null
                        if (v != null && v != 0.0 && !v.isNaN()) gs.lineWidth = v
                    }
                }
                "g" -> setColor(true, op, "gray")
                "G" -> setColor(false, op, "gray")
                "rg" -> setColor(true, op, "rgb")
                "RG" -> setColor(false, op, "rgb")
                "k" -> setColor(true, op, "cmyk")
                "K" -> setColor(false, op, "cmyk")
                "cs" -> {
                    setColor(true, op, csSpace(nameOf(a.getOrNull(0))))
                    gs.fill = ColorState(gs.fill.space, blackValues(gs.fill.space), gs.fill.ops)
                }
                "CS" -> setColor(false, op, csSpace(nameOf(a.getOrNull(0))))
                "sc", "scn" -> setColor(true, op)
                "SC", "SCN" -> setColor(false, op)

                "m" -> {
                    if (pathStart < 0) pathStart = i
                    cur = apply(gs.ctm, numOf(a.getOrNull(0)), numOf(a.getOrNull(1)))
                    subStart = cur
                }
                "l" -> {
                    if (pathStart < 0) pathStart = i
                    val p = apply(gs.ctm, numOf(a.getOrNull(0)), numOf(a.getOrNull(1)))
                    pathSegs.add(Segment(cur[0], cur[1], p[0], p[1]))
                    cur = p
                }
                "c", "v", "y" -> {
                    if (pathStart < 0) pathStart = i
                    val n = if (op.op == "c") 4 else 2
                    cur = apply(gs.ctm, numOf(a.getOrNull(n)), numOf(a.getOrNull(n + 1)))
                    pathCurves = true
                }
                "h" -> {
                    if (cur[0] != subStart[0] || cur[1] != subStart[1]) pathSegs.add(Segment(cur[0], cur[1], subStart[0], subStart[1]))
                    cur = subStart
                }
                "re" -> {
                    if (pathStart < 0) pathStart = i
                    val x = numOf(a.getOrNull(0))
                    val y = numOf(a.getOrNull(1))
                    val w = numOf(a.getOrNull(2))
                    val h = numOf(a.getOrNull(3))
                    val pts = listOf(apply(gs.ctm, x, y), apply(gs.ctm, x + w, y), apply(gs.ctm, x + w, y + h), apply(gs.ctm, x, y + h))
                    pathRects.add(rectFromPoints(pts))
                    for (k in 0 until 4) {
                        val p = pts[k]
                        val q = pts[(k + 1) % 4]
                        pathSegs.add(Segment(p[0], p[1], q[0], q[1]))
                    }
                    cur = pts[0]
                    subStart = cur
                }
                "S", "s" -> flushPath(i, "stroke")
                "f", "F", "f*" -> flushPath(i, "fill")
                "B", "B*", "b", "b*" -> flushPath(i, "fillStroke")
                "n" -> flushPath(i, "none")

                "BT" -> {
                    tm = IDENTITY
                    tlm = IDENTITY
                    btIndex = i
                    openRuns = ArrayList()
                }
                "ET" -> {
                    for (r in openRuns) r.etIndex = i
                    openRuns = ArrayList()
                    btIndex = -1
                }
                "Tc" -> gs.text.charSpacing = numOf(a.getOrNull(0))
                "Tw" -> gs.text.wordSpacing = numOf(a.getOrNull(0))
                "Tz" -> gs.text.hScale = numOf(a.getOrNull(0)) / 100
                "TL" -> gs.text.leading = numOf(a.getOrNull(0))
                "Ts" -> gs.text.rise = numOf(a.getOrNull(0))
                "Tr" -> gs.text.render = numOf(a.getOrNull(0))
                "Tf" -> {
                    val key = nameOf(a.getOrNull(0))
                    gs.text.fontKey = key
                    gs.text.size = numOf(a.getOrNull(1))
                    gs.text.font = fontFromResources(key)
                    if (gs.text.font == null) out.warnings.add("Font /$key not found in resources (${stream.id})")
                }
                "Td" -> {
                    tlm = mul(translate(numOf(a.getOrNull(0)), numOf(a.getOrNull(1))), tlm)
                    tm = tlm
                }
                "TD" -> {
                    gs.text.leading = -numOf(a.getOrNull(1))
                    tlm = mul(translate(numOf(a.getOrNull(0)), numOf(a.getOrNull(1))), tlm)
                    tm = tlm
                }
                "Tm" -> {
                    tlm = doubleArrayOf(numOf(a.getOrNull(0)), numOf(a.getOrNull(1)), numOf(a.getOrNull(2)), numOf(a.getOrNull(3)), numOf(a.getOrNull(4)), numOf(a.getOrNull(5)))
                    tm = tlm
                }
                "T*" -> {
                    tlm = mul(translate(0.0, -gs.text.leading), tlm)
                    tm = tlm
                }
                "Tj" -> show(i, op, a.take(1))
                "TJ" -> show(i, op, (a.getOrNull(0) as? Operand.Arr)?.v ?: emptyList())
                "'" -> {
                    tlm = mul(translate(0.0, -gs.text.leading), tlm)
                    tm = tlm
                    show(i, op, a.take(1))
                }
                "\"" -> {
                    gs.text.wordSpacing = numOf(a.getOrNull(0))
                    gs.text.charSpacing = numOf(a.getOrNull(1))
                    tlm = mul(translate(0.0, -gs.text.leading), tlm)
                    tm = tlm
                    show(i, op, a.drop(2).take(1))
                }

                "Do" -> {
                    val key = nameOf(a.getOrNull(0))
                    val xobjects = getDict(stream.resources, "XObject")
                    val raw = xobjects?.get(key)
                    val xo = xobjects?.lookup(key) as? PdfStream ?: continue
                    val sub = getName(xo.dict, "Subtype")
                    if (sub == "Image") {
                        out.images.add(ImageItem(stream.id, i, rectFromPoints(unitSquare()), gs.ctm, out.paths.size + out.images.size, key, raw as? PdfRef))
                    } else if (sub == "Form" && raw is PdfRef) {
                        val id = "xobj:${raw.objectNumber}-${raw.generationNumber}"
                        if (id in active || depth > 12) {
                            out.warnings.add("Recursive or too deeply nested form XObject $id skipped")
                            continue
                        }
                        var info = out.streams[id]
                        if (info != null) info.uses++
                        else {
                            info = StreamInfo(id, parseContent(streamBytes(xo)), getDict(xo.dict, "Resources") ?: stream.resources, raw, 1)
                            out.streams[id] = info
                        }
                        val fm = numbers(getArray(xo.dict, "Matrix"))
                        val formMatrix = if (fm.size == 6) fm else IDENTITY
                        val inner = gs.copy(ctm = mul(formMatrix, gs.ctm))
                        active.add(id)
                        // Each painting of a shared form produces runs again; only the first use is extracted to
                        // keep one model element per operator.
                        if (info.uses == 1) runStream(info, inner, depth + 1, active)
                        active.remove(id)
                    }
                }
                "BI" -> out.images.add(ImageItem(stream.id, i, rectFromPoints(unitSquare()), gs.ctm, out.paths.size + out.images.size))
            }
        }
        if (openRuns.isNotEmpty()) out.warnings.add("Unterminated text object in ${stream.id}")
    }
}
