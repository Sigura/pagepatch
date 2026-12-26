package com.pagepatch.core.edit

import com.pagepatch.core.Color
import com.pagepatch.core.Matrix
import com.pagepatch.core.PdfError
import com.pagepatch.core.Rect
import com.pagepatch.core.invert
import com.pagepatch.core.mul
import com.pagepatch.core.pdf.JsNumber
import com.pagepatch.core.translate
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.zip.Deflater

/** Port of edit/ops.ts. */

/** `Number(n.toFixed(digits))`: JS rounds the exact binary value half away from zero, as BigDecimal does. */
internal fun jsToFixed(n: Double, digits: Int): Double = if (n.isNaN() || n.isInfinite()) n else BigDecimal(n).setScale(digits, RoundingMode.HALF_UP).toDouble()

/** `n.toFixed(digits)` as a string (finite n under 1e21): half away from zero on the exact value, "-0.0" kept. */
fun jsFixed(n: Double, digits: Int): String {
    val s = BigDecimal(n).setScale(digits, RoundingMode.HALF_UP).toPlainString()
    return if (n < 0 && !s.startsWith("-")) "-$s" else s
}

/** `String(Number(n) || 0)`: NaN and -0 print as 0. */
internal fun jsNumOr0(v: Double): String = if (v == 0.0 || v.isNaN()) "0" else JsNumber.toJsString(v)

/** `String(Number(n.toFixed(4)) || 0)`. */
fun num(n: Double): String = jsNumOr0(jsToFixed(n, 4))

internal fun precision12(n: Double): String = jsNumOr0(if (n.isNaN() || n.isInfinite() || n == 0.0) n else BigDecimal(n).round(MathContext(12, RoundingMode.HALF_UP)).toDouble())

/** `cm` operator that translates by (dx, dy) in user space when the current CTM is `ctm`. */
fun translateIn(ctm: Matrix, dx: Double, dy: Double): String {
    val inv = invert(ctm) ?: throw PdfError(PdfError.Code.UNSUPPORTED, "Degenerate transformation matrix")
    // Full precision: under a scaled CTM (an image's) the entries are divided by the scale, and 4 decimals would move it by up to 0.01 pt.
    return mul(mul(ctm, translate(dx, dy)), inv).joinToString(" ") { precision12(it) } + " cm"
}

fun colorOp(c: Color?, stroke: Boolean): String {
    val v = c?.values ?: listOf(0.0)
    val op = when (c?.space) { "rgb" -> "rg"; "cmyk" -> "k"; else -> "g" }
    if (c?.space == "other") return if (stroke) "0 G" else "0 g"
    return v.joinToString(" ") { num(it) } + " " + if (stroke) op.uppercase() else op
}

private const val BG_PAD = 1.0

private val IDENTITY_VALUES = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

/** Fill under text: `bbox` in user space, painted where the CTM is `ctm`. */
fun backgroundFill(c: Color, bbox: Rect, ctm: Matrix): String {
    val inv = invert(ctm) ?: throw PdfError(PdfError.Code.UNSUPPORTED, "Degenerate transformation matrix")
    val toUser = if (ctm.indices.all { ctm[it] == IDENTITY_VALUES[it] }) "" else inv.joinToString(" ") { num(it) } + " cm "
    val r = listOf(bbox.x0 - BG_PAD, bbox.y0 - BG_PAD, bbox.x1 - bbox.x0 + 2 * BG_PAD, bbox.y1 - bbox.y0 + 2 * BG_PAD)
    return "q $toUser${colorOp(c, false)} ${r.joinToString(" ") { num(it) }} re f Q"
}

fun shiftRect(r: Rect, dx: Double, dy: Double) = Rect(r.x0 + dx, r.y0 + dy, r.x1 + dx, r.y1 + dy)

fun union(rs: List<Rect>) = Rect(rs.minOf { it.x0 }, rs.minOf { it.y0 }, rs.maxOf { it.x1 }, rs.maxOf { it.y1 })

/** pdf-lib's `flateStream`: zlib at the default level, as pako writes it. */
internal fun deflate(bytes: ByteArray): ByteArray {
    val d = Deflater(6)
    d.setInput(bytes)
    d.finish()
    val out = ByteArrayOutputStream(bytes.size / 2 + 64)
    val buf = ByteArray(8192)
    while (!d.finished()) out.write(buf, 0, d.deflate(buf))
    d.end()
    return out.toByteArray()
}
