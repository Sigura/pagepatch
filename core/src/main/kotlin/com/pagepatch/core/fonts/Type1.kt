package com.pagepatch.core.fonts

import com.pagepatch.core.pdf.JsNumber

class PathCmd(val op: Char, val p: DoubleArray)
class Type1Glyph(val path: List<PathCmd>, val width: Double)

/** Characters JavaScript's \s matches, for regexes ported from the reference (Java's \s is ASCII only). */
internal const val JS_S = "\\t\\n\\x0B\\f\\r \\xA0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"

class Type1Program(
    val fontMatrix: DoubleArray,
    val encoding: Array<String?>,
    val charStrings: LinkedHashMap<String, ByteArray>,
    val subrs: Array<ByteArray?>,
) {
    private val cache = HashMap<String, Type1Glyph?>()

    fun glyph(name: String): Type1Glyph? {
        if (!cache.containsKey(name)) cache[name] = charStrings[name]?.let { runCharString(this, it) }
        return cache[name]
    }
}

private const val EEXEC_KEY = 55665
private const val CHARSTRING_KEY = 4330

private fun decrypt(data: ByteArray, key: Int, discard: Int): ByteArray {
    var r = key
    val out = ByteArray(maxOf(0, data.size - discard))
    for (i in data.indices) {
        val c = data[i].toInt() and 0xff
        if (i >= discard) out[i - discard] = (c xor (r shr 8)).toByte()
        r = ((c + r) * 52845 + 22719) and 0xffff
    }
    return out
}

private fun isHex(b: Int) = b in 48..57 || b in 65..70 || b in 97..102
private fun isWs(b: Int) = b == 32 || b == 9 || b == 10 || b == 13 || b == 12 || b == 0

private fun hexDecode(data: ByteArray): ByteArray {
    val out = java.io.ByteArrayOutputStream(data.size / 2)
    var hi = -1
    for (x in data) {
        val b = x.toInt() and 0xff
        if (!isHex(b)) continue
        val v = Character.digit(b, 16)
        if (hi < 0) hi = v else { out.write((hi shl 4) or v); hi = -1 }
    }
    return out.toByteArray()
}

private fun latin1(b: ByteArray) = String(b, Charsets.ISO_8859_1)

private val FONT_MATRIX = Regex("/FontMatrix[$JS_S]*\\[([^\\]]*)\\]")
private val STD_ENCODING = Regex("/Encoding[$JS_S]+StandardEncoding")
private val DUP_PUT = Regex("dup[$JS_S]+(\\d+)[$JS_S]*/([^$JS_S/\\[\\]{}()<>]+)[$JS_S]+put")
private val LEN_IV = Regex("/lenIV[$JS_S]+(-?\\d+)")
private val SUBRS = Regex("/Subrs[$JS_S]+\\d+[$JS_S]+array")
private val CHARSTRINGS = Regex("/CharStrings[$JS_S]+\\d+[$JS_S]+dict")
private val SUBR_ENTRY = Regex("dup[$JS_S]+(\\d+)[$JS_S]+(\\d+)[$JS_S]+(RD|-\\|)[$JS_S]")
private val SUBR_TAIL = Regex("[$JS_S]*(NP|\\|)[$JS_S]*(noaccess[$JS_S]+put)?")
private val CS_ENTRY = Regex("/([^$JS_S/\\[\\]{}()<>]+)[$JS_S]+(\\d+)[$JS_S]+(RD|-\\|)[$JS_S]")
private val JS_SPLIT = Regex("[$JS_S]+")

internal fun jsTrim(s: String): String = s.trim { it in " \t\n\u000B\u000C\r\u00A0\u1680\u2028\u2029\u202F\u205F\u3000\uFEFF" || it in '\u2000'..'\u200A' }

/** Number(s) of JavaScript for a token (NaN when it is not a number). */
internal fun jsNumberOrNaN(s: String): Double = JsNumber.number(s) ?: Double.NaN

/**
 * Parses an embedded Type1 program (PDF FontFile: cleartext part of `length1` bytes followed by
 * the eexec-encrypted part, binary or hex).
 */
fun parseType1(bytes: ByteArray, length1: Int): Type1Program {
    var clearEnd = if (length1 > 0 && length1 < bytes.size) length1 else -1
    val text = latin1(bytes)
    if (clearEnd < 0 || !text.substring(maxOf(0, clearEnd - 30), minOf(text.length, clearEnd + 10)).contains("eexec")) {
        val at = text.indexOf("eexec")
        if (at < 0) throw IllegalArgumentException("Type1 program has no eexec section")
        clearEnd = at + 5
    }
    while (clearEnd < bytes.size && isWs(bytes[clearEnd].toInt() and 0xff)) clearEnd++
    val clear = text.substring(0, clearEnd)
    var enc = bytes.copyOfRange(clearEnd, bytes.size)
    if (enc.size >= 4 && (0..3).all { isHex(enc[it].toInt() and 0xff) }) enc = hexDecode(enc)
    val priv = decrypt(enc, EEXEC_KEY, 4)
    val privText = latin1(priv)

    var fontMatrix = FONT_MATRIX.find(clear)?.let { m -> jsTrim(m.groupValues[1]).split(JS_SPLIT).map { jsNumberOrNaN(it) }.toDoubleArray() }
        ?: doubleArrayOf(0.001, 0.0, 0.0, 0.001, 0.0, 0.0)
    if (fontMatrix.size != 6 || fontMatrix.any { !it.isFinite() }) fontMatrix = doubleArrayOf(0.001, 0.0, 0.0, 0.001, 0.0, 0.0)

    val encoding = arrayOfNulls<String>(256)
    if (STD_ENCODING.containsMatchIn(clear)) Encodings.standard.forEachIndexed { i, n -> encoding[i] = n }
    else for (m in DUP_PUT.findAll(clear)) {
        val code = m.groupValues[1].toDouble()
        if (code < 256) encoding[code.toInt()] = m.groupValues[2]
    }

    val lenIV = LEN_IV.find(privText)?.groupValues?.get(1)?.toInt() ?: 4
    fun decodeCs(from: Int, len: Int): ByteArray {
        val b = priv.copyOfRange(minOf(from, priv.size), minOf(from + len, priv.size))
        return if (lenIV < 0) b else decrypt(b, CHARSTRING_KEY, lenIV)
    }

    val subrs = ArrayList<ByteArray?>()
    val subrsAt = SUBRS.find(privText)?.range?.first ?: -1
    val csAt = CHARSTRINGS.find(privText)?.range?.first ?: -1
    if (csAt < 0) throw IllegalArgumentException("Type1 program has no CharStrings")
    if (subrsAt >= 0) {
        var pos = privText.indexOf("array", subrsAt) + 5
        while (true) {
            while (pos < privText.length && isWs(priv[pos].toInt() and 0xff)) pos++
            if (pos > privText.length) break
            val m = SUBR_ENTRY.matchAt(privText, pos) ?: break
            val start = m.range.last + 1
            val len = m.groupValues[2].toInt()
            val idx = m.groupValues[1].toInt()
            while (subrs.size <= idx) subrs.add(null)
            subrs[idx] = decodeCs(start, len)
            pos = start + len
            if (pos <= privText.length) SUBR_TAIL.matchAt(privText, pos)?.let { pos = it.range.last + 1 }
        }
    }
    val charStrings = LinkedHashMap<String, ByteArray>()
    var from = csAt
    while (from <= privText.length) {
        val m = CS_ENTRY.find(privText, from) ?: break
        val start = m.range.last + 1
        val len = m.groupValues[2].toInt()
        // A Map keeps the first insertion position when a name repeats; the value is the last one.
        charStrings[m.groupValues[1]] = decodeCs(start, len)
        from = start + len
    }
    return Type1Program(fontMatrix, encoding, charStrings, subrs.toTypedArray())
}

/** Type1 charstring interpreter (hints ignored; flex, hint replacement and seac handled). */
private fun runCharString(font: Type1Program, cs: ByteArray, depth: Int = 0): Type1Glyph {
    val path = ArrayList<PathCmd>()
    var width = 0.0
    var x = 0.0
    var y = 0.0
    var lsb = 0.0
    val stack = ArrayList<Double>()
    val ps = ArrayList<Double>()
    var flex: ArrayList<DoubleArray>? = null
    var open = false
    // JavaScript reads past the end of an array as undefined, which turns arithmetic into NaN.
    fun s(i: Int) = if (i < stack.size) stack[i] else Double.NaN
    fun moveTo(nx: Double, ny: Double) {
        x = nx; y = ny
        flex?.let { it.add(doubleArrayOf(x, y)); return }
        if (open) path.add(PathCmd('Z', DoubleArray(0)))
        path.add(PathCmd('M', doubleArrayOf(x, y)))
        open = true
    }
    fun lineTo(nx: Double, ny: Double) { x = nx; y = ny; path.add(PathCmd('L', doubleArrayOf(x, y))) }
    fun curveTo(dx1: Double, dy1: Double, dx2: Double, dy2: Double, dx3: Double, dy3: Double) {
        val x1 = x + dx1; val y1 = y + dy1; val x2 = x1 + dx2; val y2 = y1 + dy2
        x = x2 + dx3; y = y2 + dy3
        path.add(PathCmd('C', doubleArrayOf(x1, y1, x2, y2, x, y)))
    }
    fun pop(): Double? = if (stack.isEmpty()) null else stack.removeAt(stack.size - 1)
    fun splice(n: Int): MutableList<Double?> {
        val start = maxOf(0, stack.size - n)
        val out = ArrayList<Double?>(stack.subList(start, stack.size))
        repeat(stack.size - start) { stack.removeAt(stack.size - 1) }
        return out
    }
    var done = false

    fun exec(data: ByteArray, level: Int) {
        if (level > 10) throw IllegalStateException("Type1 subroutine nesting too deep")
        fun at(i: Int): Double = if (i < data.size) (data[i].toInt() and 0xff).toDouble() else Double.NaN
        fun bit(i: Int): Int = if (i < data.size) data[i].toInt() and 0xff else 0
        var i = 0
        while (i < data.size && !done) {
            val v = data[i++].toInt() and 0xff
            if (v >= 32) {
                when {
                    v <= 246 -> stack.add((v - 139).toDouble())
                    v <= 250 -> stack.add((v - 247) * 256 + at(i++) + 108)
                    v <= 254 -> stack.add(-(v - 251) * 256.0 - at(i++) - 108)
                    else -> { stack.add(((bit(i) shl 24) or (bit(i + 1) shl 16) or (bit(i + 2) shl 8) or bit(i + 3)).toDouble()); i += 4 }
                }
                continue
            }
            when (v) {
                1, 3 -> stack.clear()
                4 -> { moveTo(x, y + (stack.getOrNull(0) ?: 0.0)); stack.clear() }
                5 -> { lineTo(x + s(0), y + s(1)); stack.clear() }
                6 -> { lineTo(x + s(0), y); stack.clear() }
                7 -> { lineTo(x, y + s(0)); stack.clear() }
                8 -> { curveTo(s(0), s(1), s(2), s(3), s(4), s(5)); stack.clear() }
                9 -> { if (open) path.add(PathCmd('Z', DoubleArray(0))); open = false; stack.clear() }
                10 -> {
                    val n = pop()
                    val sub = if (n != null && n >= 0 && n == Math.floor(n) && n < font.subrs.size) font.subrs[n.toInt()] else null
                    if (sub != null) exec(sub, level + 1)
                }
                11 -> return
                13 -> { lsb = s(0); width = s(1); x = lsb; y = 0.0; stack.clear() }
                14 -> done = true
                21 -> { moveTo(x + s(0), y + s(1)); stack.clear() }
                22 -> { moveTo(x + s(0), y); stack.clear() }
                30 -> { curveTo(0.0, s(0), s(1), s(2), s(3), 0.0); stack.clear() }
                31 -> { curveTo(s(0), 0.0, s(1), s(2), 0.0, s(3)); stack.clear() }
                12 -> {
                    val e = if (i < data.size) data[i].toInt() and 0xff else -1
                    i++
                    when (e) {
                        6 -> {
                            val a = splice(5)
                            while (a.size < 5) a.add(null)
                            val (asb, adx, ady, bchar, achar) = a
                            val std = Encodings.standard
                            fun nameAt(c: Double?) = if (c != null && c >= 0 && c == Math.floor(c) && c < 256) std[c.toInt()] else null
                            val base = nameAt(bchar)?.let { font.charStrings[it] }
                            val acc = nameAt(achar)?.let { font.charStrings[it] }
                            if (depth > 2 || base == null || acc == null) throw IllegalStateException("Type1 seac references missing glyphs")
                            val bg = runCharString(font, base, depth + 1)
                            val ag = runCharString(font, acc, depth + 1)
                            path.addAll(bg.path)
                            val ox = adx!! - asb!! + lsb
                            for (c in ag.path) path.add(PathCmd(c.op, DoubleArray(c.p.size) { k -> c.p[k] + if (k % 2 == 0) ox else ady!! }))
                            width = bg.width
                            open = false
                            done = true
                        }
                        7 -> { lsb = s(0); width = s(2); x = lsb; y = s(1); stack.clear() }
                        12 -> {
                            val b = pop() ?: Double.NaN
                            val a = pop() ?: Double.NaN
                            stack.add(a / b)
                        }
                        16 -> {
                            val other = pop()
                            val n = pop()
                            val args = if (n == null || n.isNaN()) mutableListOf() else splice(if (n <= 0) 0 else n.toInt())
                            if (other == 1.0) flex = ArrayList()
                            else if (other == 0.0) {
                                val pts = flex ?: ArrayList()
                                flex = null
                                if (pts.size >= 7) {
                                    val (p1, p2, p3, p4, p5, p6) = pts.subList(1, 7)
                                    path.add(PathCmd('C', doubleArrayOf(p1[0], p1[1], p2[0], p2[1], p3[0], p3[1])))
                                    path.add(PathCmd('C', doubleArrayOf(p4[0], p4[1], p5[0], p5[1], p6[0], p6[1])))
                                    x = p6[0]; y = p6[1]
                                }
                                ps.add(y); ps.add(x)
                            } else if (other == 2.0) {
                                // flex point marker; the point was recorded by the preceding rmoveto
                            } else for (a in args.reversed()) ps.add(a ?: Double.NaN)
                        }
                        17 -> stack.add(if (ps.isEmpty()) 0.0 else ps.removeAt(ps.size - 1))
                        33 -> { x = s(0); y = s(1); stack.clear() }
                        else -> stack.clear()
                    }
                }
                else -> stack.clear()
            }
        }
    }
    exec(cs, 0)
    if (open) path.add(PathCmd('Z', DoubleArray(0)))
    return Type1Glyph(path, width)
}

private operator fun <T> List<T>.component6(): T = this[5]
