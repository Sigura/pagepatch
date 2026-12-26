package com.pagepatch.core.fonts

/**
 * Port of fonts/cff.ts (top DICT, charset and built-in encoding of bare CFF programs), plus the glyph names
 * fontkit reads from the same data (string INDEX and charset), which the reference uses through fontkit.
 */
class CffInfo(
    val fontMatrix: DoubleArray,
    val numGlyphs: Int,
    val isCid: Boolean,
    /** gid → SID (name-keyed) or CID (CID-keyed). */
    val charset: IntArray,
    /** code → gid from the built-in encoding (name-keyed fonts). */
    val encoding: LinkedHashMap<Int, Int>,
    /** Encoding offset 0: the predefined StandardEncoding (resolved by glyph name). */
    val standardEncoding: Boolean,
)

private class CffIndex(val items: List<IntRange>, val end: Int)

/** Bytes as JavaScript reads a Uint8Array: past the end is undefined, which bit operations treat as 0. */
private fun ByteArray.u8(i: Int): Int = if (i in indices) this[i].toInt() and 0xff else 0

private fun readIndex(b: ByteArray, pos: Int): CffIndex {
    val count = (b.u8(pos) shl 8) or b.u8(pos + 1)
    if (count == 0) return CffIndex(emptyList(), pos + 2)
    val offSize = b.u8(pos + 2)
    val offAt = pos + 3
    fun off(i: Int): Int {
        var v = 0
        for (k in 0 until offSize) v = (v shl 8) or b.u8(offAt + i * offSize + k)
        return v
    }
    val dataAt = offAt + (count + 1) * offSize - 1
    val items = (0 until count).map { i -> (dataAt + off(i)) until (dataAt + off(i + 1)) }
    return CffIndex(items, dataAt + off(count))
}

private fun ByteArray.slice(r: IntRange): ByteArray {
    val from = r.first.coerceIn(0, size)
    val to = (r.last + 1).coerceIn(from, size)
    return copyOfRange(from, to)
}

internal fun readCffDict(d: ByteArray): LinkedHashMap<Int, DoubleArray> {
    val out = LinkedHashMap<Int, DoubleArray>()
    var ops = ArrayList<Double>()
    var i = 0
    val nib = arrayOf("0", "1", "2", "3", "4", "5", "6", "7", "8", "9", ".", "E", "E-", "", "-")
    while (i < d.size) {
        val b0 = d.u8(i)
        when {
            b0 <= 21 -> {
                val key = if (b0 == 12) 1200 + d.u8(i + 1) else b0
                i += if (b0 == 12) 2 else 1
                out[key] = ops.toDoubleArray()
                ops = ArrayList()
            }
            b0 == 28 -> { ops.add((((d.u8(i + 1) shl 24) or (d.u8(i + 2) shl 16)) shr 16).toDouble()); i += 3 }
            b0 == 29 -> { ops.add(((d.u8(i + 1) shl 24) or (d.u8(i + 2) shl 16) or (d.u8(i + 3) shl 8) or d.u8(i + 4)).toDouble()); i += 5 }
            b0 == 30 -> {
                val sb = StringBuilder()
                i++
                var end = false
                while (!end && i < d.size) {
                    for (n in intArrayOf(d.u8(i) shr 4, d.u8(i) and 15)) {
                        if (n == 15) { end = true; break }
                        sb.append(nib[n])
                    }
                    i++
                }
                ops.add(jsNumberOrNaN(sb.toString()))
            }
            b0 in 32..246 -> { ops.add((b0 - 139).toDouble()); i++ }
            b0 in 247..250 -> { ops.add(((b0 - 247) * 256 + d.u8(i + 1) + 108).toDouble()); i += 2 }
            b0 in 251..254 -> { ops.add((-(b0 - 251) * 256 - d.u8(i + 1) - 108).toDouble()); i += 2 }
            else -> i++
        }
    }
    return out
}

fun readCff(b: ByteArray): CffInfo {
    if (b.size < 4 || b[0].toInt() != 1) throw IllegalArgumentException("not a CFF program")
    val hdrSize = b.u8(2)
    val names = readIndex(b, hdrSize)
    val tops = readIndex(b, names.end)
    val top = readCffDict(tops.items.firstOrNull()?.let { b.slice(it) } ?: ByteArray(0))
    val fm = top[1207]
    val fontMatrix = if (fm != null && fm.size == 6) fm else doubleArrayOf(0.001, 0.0, 0.0, 0.001, 0.0, 0.0)
    val csOff = top[17]?.getOrNull(0) ?: throw IllegalArgumentException("CFF program has no CharStrings")
    val numGlyphs = readIndex(b, csOff.toInt()).items.size
    val isCid = top.containsKey(1230)

    val charset = ArrayList<Int>().apply { add(0) }
    val csetOff = (top[15]?.getOrNull(0) ?: 0.0).toInt()
    if (csetOff > 2) {
        val fmt = b.u8(csetOff)
        var p = csetOff + 1
        if (fmt == 0) {
            while (charset.size < numGlyphs) { charset.add((b.u8(p) shl 8) or b.u8(p + 1)); p += 2 }
        } else {
            while (charset.size < numGlyphs && p < b.size) {
                val first = (b.u8(p) shl 8) or b.u8(p + 1)
                val left = if (fmt == 1) b.u8(p + 2) else (b.u8(p + 2) shl 8) or b.u8(p + 3)
                p += if (fmt == 1) 3 else 4
                var k = 0
                while (k <= left && charset.size < numGlyphs) { charset.add(first + k); k++ }
            }
        }
    } else {
        // Predefined charsets (ISOAdobe/Expert): ISOAdobe maps gid → SID 1:1 for the first 229 glyphs.
        for (g in 1 until numGlyphs) charset.add(g)
    }

    val encoding = LinkedHashMap<Int, Int>()
    val encOff = (top[16]?.getOrNull(0) ?: 0.0).toInt()
    if (!isCid && encOff > 1) {
        val fmt = b.u8(encOff) and 0x7f
        var p = encOff + 1
        if (fmt == 0) {
            val n = b.u8(p++)
            for (g in 1..n) encoding[b.u8(p++)] = g
        } else if (fmt == 1) {
            val nRanges = b.u8(p++)
            var g = 1
            repeat(nRanges) {
                val first = b.u8(p); val left = b.u8(p + 1)
                p += 2
                for (k in 0..left) encoding[first + k] = g++
            }
        }
    }
    return CffInfo(fontMatrix, numGlyphs, isCid, charset.toIntArray(), encoding, !isCid && encOff == 0)
}

/** Glyph names the way fontkit's CFFFont.getGlyphName gives them (null for CID-keyed fonts). */
class CffNames(b: ByteArray) {
    private val names: Array<String?>

    init {
        val hdrSize = b.u8(2)
        val nameIdx = readIndex(b, hdrSize)
        val tops = readIndex(b, nameIdx.end)
        val strings = readIndex(b, tops.end).items.map { String(b.slice(it), Charsets.ISO_8859_1) }
        val top = readCffDict(tops.items.firstOrNull()?.let { b.slice(it) } ?: ByteArray(0))
        val cs = (top[17]?.getOrNull(0) ?: 0.0).toInt()
        val n = readIndex(b, cs).items.size
        val std = ReferenceData.cff.obj["standardStrings"]!!.arr.map { it.str }
        fun string(sid: Int): String? = if (sid < std.size) std[sid] else strings.getOrNull(sid - std.size)
        names = arrayOfNulls(n)
        if (!top.containsKey(1230)) {
            val off = (top[15]?.getOrNull(0) ?: 0.0).toInt()
            if (off < 3) {
                val predefined = ReferenceData.cff.obj[listOf("ISOAdobe", "Expert", "ExpertSubset")[off]]!!.arr
                for (g in 0 until n) names[g] = (predefined.getOrNull(g) as? com.pagepatch.core.json.Json.Str)?.value
            } else {
                if (n > 0) names[0] = ".notdef"
                val fmt = b.u8(off)
                var p = off + 1
                if (fmt == 0) {
                    for (g in 1 until n) { names[g] = string((b.u8(p) shl 8) or b.u8(p + 1)); p += 2 }
                } else if (fmt == 1 || fmt == 2) {
                    var count = 0
                    while (count < n - 1) {
                        val first = (b.u8(p) shl 8) or b.u8(p + 1)
                        val left = if (fmt == 1) b.u8(p + 2) else (b.u8(p + 2) shl 8) or b.u8(p + 3)
                        p += if (fmt == 1) 3 else 4
                        for (k in 0..left) if (count + k + 1 < n) names[count + k + 1] = string(first + k)
                        count += left + 1
                    }
                }
            }
        }
    }

    fun nameOf(gid: Int): String? = names.getOrNull(gid)
}

/** fontkit's CFFGlyph._getPath: Type2 charstrings with local and global subroutines, in font units. */
class CffCharstrings(private val b: ByteArray) {
    private val charStrings: List<IntRange>
    private val gsubrs: List<IntRange>
    private val privates: List<List<IntRange>>
    private val fdSelect: ((Int) -> Int)?

    init {
        val names = readIndex(b, b.u8(2))
        val tops = readIndex(b, names.end)
        val top = readCffDict(tops.items.firstOrNull()?.let { b.slice(it) } ?: ByteArray(0))
        val strings = readIndex(b, tops.end)
        gsubrs = readIndex(b, strings.end).items
        charStrings = readIndex(b, top.getValue(17)[0].toInt()).items
        fun subrsOf(priv: DoubleArray?): List<IntRange> {
            if (priv == null || priv.size < 2) return emptyList()
            val at = priv[1].toInt()
            val dict = readCffDict(b.slice(at until at + priv[0].toInt()))
            val off = dict[19]?.getOrNull(0) ?: return emptyList()
            return readIndex(b, at + off.toInt()).items
        }
        val fdArray = top[1236]?.getOrNull(0)
        val fdSel = top[1237]?.getOrNull(0)
        if (fdArray != null && fdSel != null) {
            privates = readIndex(b, fdArray.toInt()).items.map { subrsOf(readCffDict(b.slice(it))[18]) }
            val at = fdSel.toInt()
            fdSelect = when (b.u8(at)) {
                0 -> { gid -> b.u8(at + 1 + gid) }
                3 -> { gid ->
                    val n = (b.u8(at + 1) shl 8) or b.u8(at + 2)
                    var fd = 0
                    for (i in 0 until n) {
                        val r = at + 3 + 3 * i
                        val first = (b.u8(r) shl 8) or b.u8(r + 1)
                        if (first > gid) break
                        fd = b.u8(r + 2)
                    }
                    fd
                }
                else -> throw IllegalStateException("Unknown FDSelect version ${b.u8(at)}")
            }
        } else {
            privates = listOf(subrsOf(top[18]))
            fdSelect = null
        }
    }

    private fun bias(n: Int) = if (n < 1240) 107 else if (n < 33900) 1131 else 32768

    fun path(gid: Int): List<Pair<String, DoubleArray>> {
        val str = charStrings.getOrNull(gid) ?: return emptyList()
        val subrs = privates.getOrNull(fdSelect?.invoke(gid) ?: 0) ?: emptyList()
        val path = ArrayList<Pair<String, DoubleArray>>()
        // A JS array: shift/pop on an empty stack give undefined, which arithmetic turns into NaN.
        val stack = ArrayList<Double>()
        fun shift() = if (stack.isEmpty()) Double.NaN else stack.removeAt(0)
        fun pop() = if (stack.isEmpty()) Double.NaN else stack.removeAt(stack.size - 1)
        val trans = HashMap<Int, Double>()
        var nStems = 0
        var widthSeen = false
        var x = 0.0
        var y = 0.0
        var open = false
        fun checkWidth() { if (!widthSeen) { widthSeen = true; shift() } }
        fun parseStems() { if (stack.size % 2 != 0) checkWidth(); nStems += stack.size shr 1; stack.clear() }
        fun moveTo() { if (open) path.add("closePath" to DoubleArray(0)); path.add("moveTo" to doubleArrayOf(x, y)); open = true }
        fun line() = path.add("lineTo" to doubleArrayOf(x, y))
        fun curve(vararg p: Double) = path.add("bezierCurveTo" to p)
        var depth = 0

        fun parse(start: Int, endAt: Int) {
            if (++depth > 64) throw IllegalStateException("CFF subroutines nest too deep")
            var pos = start
            fun u8() = b.u8(pos++)
            loop@ while (pos < endAt) {
                var op = u8()
                if (op < 32) {
                    when (op) {
                        1, 3, 18, 23 -> parseStems()
                        4 -> { if (stack.size > 1) checkWidth(); y += shift(); moveTo() }
                        5 -> while (stack.size >= 2) { x += shift(); y += shift(); line() }
                        6, 7 -> {
                            var phase = op == 6
                            while (stack.size >= 1) { if (phase) x += shift() else y += shift(); line(); phase = !phase }
                        }
                        8 -> while (stack.size > 0) {
                            val c1x = x + shift(); val c1y = y + shift(); val c2x = c1x + shift(); val c2y = c1y + shift()
                            x = c2x + shift(); y = c2y + shift(); curve(c1x, c1y, c2x, c2y, x, y)
                        }
                        10, 29 -> {
                            val list = if (op == 10) subrs else gsubrs
                            val subr = list.getOrNull((pop() + bias(list.size)).let { if (it.isNaN()) -1 else it.toInt() })
                            if (subr != null) parse(subr.first, subr.last + 1)
                        }
                        11 -> { depth--; return }
                        14 -> {
                            if (stack.size > 0) checkWidth()
                            if (open) { path.add("closePath" to DoubleArray(0)); open = false }
                        }
                        15 -> throw IllegalStateException("vsindex operator not supported in CFF v1")
                        16 -> throw IllegalStateException("blend operator not supported in CFF v1")
                        19, 20 -> { parseStems(); pos += (nStems + 7) shr 3 }
                        21 -> { if (stack.size > 2) checkWidth(); x += shift(); y += shift(); moveTo() }
                        22 -> { if (stack.size > 1) checkWidth(); x += shift(); moveTo() }
                        24 -> {
                            while (stack.size >= 8) {
                                val c1x = x + shift(); val c1y = y + shift(); val c2x = c1x + shift(); val c2y = c1y + shift()
                                x = c2x + shift(); y = c2y + shift(); curve(c1x, c1y, c2x, c2y, x, y)
                            }
                            x += shift(); y += shift(); line()
                        }
                        25 -> {
                            while (stack.size >= 8) { x += shift(); y += shift(); line() }
                            val c1x = x + shift(); val c1y = y + shift(); val c2x = c1x + shift(); val c2y = c1y + shift()
                            x = c2x + shift(); y = c2y + shift(); curve(c1x, c1y, c2x, c2y, x, y)
                        }
                        26 -> {
                            if (stack.size % 2 != 0) x += shift()
                            while (stack.size >= 4) {
                                val c1x = x; val c1y = y + shift(); val c2x = c1x + shift(); val c2y = c1y + shift()
                                x = c2x; y = c2y + shift(); curve(c1x, c1y, c2x, c2y, x, y)
                            }
                        }
                        27 -> {
                            if (stack.size % 2 != 0) y += shift()
                            while (stack.size >= 4) {
                                val c1x = x + shift(); val c1y = y; val c2x = c1x + shift(); val c2y = c1y + shift()
                                x = c2x + shift(); y = c2y; curve(c1x, c1y, c2x, c2y, x, y)
                            }
                        }
                        28 -> { stack.add(((u8() shl 24) or (u8() shl 16) shr 16).toDouble()) }
                        30, 31 -> {
                            var phase = op == 31
                            while (stack.size >= 4) {
                                val c1x: Double; val c1y: Double; val c2x: Double; val c2y: Double
                                if (phase) {
                                    c1x = x + shift(); c1y = y; c2x = c1x + shift(); c2y = c1y + shift()
                                    y = c2y + shift(); x = c2x + (if (stack.size == 1) shift() else 0.0)
                                } else {
                                    c1x = x; c1y = y + shift(); c2x = c1x + shift(); c2y = c1y + shift()
                                    x = c2x + shift(); y = c2y + (if (stack.size == 1) shift() else 0.0)
                                }
                                curve(c1x, c1y, c2x, c2y, x, y)
                                phase = !phase
                            }
                        }
                        12 -> {
                            op = u8()
                            fun truthy(v: Double) = v != 0.0 && !v.isNaN()
                            when (op) {
                                3 -> { val a = pop(); val c = pop(); stack.add(if (truthy(a) && truthy(c)) 1.0 else 0.0) }
                                4 -> { val a = pop(); val c = pop(); stack.add(if (truthy(a) || truthy(c)) 1.0 else 0.0) }
                                5 -> stack.add(if (truthy(pop())) 0.0 else 1.0)
                                9 -> stack.add(Math.abs(pop()))
                                10 -> { val a = pop(); val c = pop(); stack.add(a + c) }
                                11 -> { val a = pop(); val c = pop(); stack.add(a - c) }
                                12 -> { val a = pop(); val c = pop(); stack.add(a / c) }
                                14 -> stack.add(-pop())
                                15 -> { val a = pop(); val c = pop(); stack.add(if (a == c) 1.0 else 0.0) }
                                18 -> pop()
                                20 -> { val v = pop(); trans[pop().toInt()] = v }
                                21 -> stack.add(trans[pop().toInt()]?.takeIf { truthy(it) } ?: 0.0)
                                22 -> { val s1 = pop(); val s2 = pop(); val v1 = pop(); val v2 = pop(); stack.add(if (v1 <= v2) s1 else s2) }
                                23 -> stack.add(Math.random())
                                24 -> { val a = pop(); val c = pop(); stack.add(a * c) }
                                26 -> stack.add(Math.sqrt(pop()))
                                27 -> { val a = pop(); stack.add(a); stack.add(a) }
                                28 -> { val a = pop(); val c = pop(); stack.add(a); stack.add(c) }
                                29 -> {
                                    val idx = pop().let { if (it < 0) 0 else if (it > stack.size - 1) stack.size - 1 else it.toInt() }
                                    stack.add(stack.getOrNull(idx) ?: Double.NaN)
                                }
                                30 -> {
                                    val n = pop().toInt()
                                    var j = pop().toInt()
                                    while (stack.size < n + 1) stack.add(Double.NaN)
                                    while (j > 0) { val t = stack[n - 1]; for (i in n - 2 downTo 0) stack[i + 1] = stack[i]; stack[0] = t; j-- }
                                    while (j < 0) { val t = stack[0]; for (i in 0..n) stack[i] = stack.getOrElse(i + 1) { Double.NaN }; stack[n - 1] = t; j++ }
                                }
                                34 -> {
                                    val c1x = x + shift(); val c1y = y; val c2x = c1x + shift(); val c2y = c1y + shift()
                                    val c3x = c2x + shift(); val c3y = c2y; val c4x = c3x + shift(); val c4y = c3y
                                    val c5x = c4x + shift(); val c5y = c4y; val c6x = c5x + shift(); val c6y = c5y
                                    x = c6x; y = c6y
                                    curve(c1x, c1y, c2x, c2y, c3x, c3y); curve(c4x, c4y, c5x, c5y, c6x, c6y)
                                }
                                35 -> {
                                    val pts = DoubleArray(12)
                                    for (i in 0..5) { x += shift(); y += shift(); pts[2 * i] = x; pts[2 * i + 1] = y }
                                    curve(*pts.copyOfRange(0, 6)); curve(*pts.copyOfRange(6, 12))
                                    shift()
                                }
                                36 -> {
                                    val c1x = x + shift(); val c1y = y + shift(); val c2x = c1x + shift(); val c2y = c1y + shift()
                                    val c3x = c2x + shift(); val c3y = c2y; val c4x = c3x + shift(); val c4y = c3y
                                    val c5x = c4x + shift(); val c5y = c4y + shift(); val c6x = c5x + shift(); val c6y = c5y
                                    x = c6x; y = c6y
                                    curve(c1x, c1y, c2x, c2y, c3x, c3y); curve(c4x, c4y, c5x, c5y, c6x, c6y)
                                }
                                37 -> {
                                    val sx = x; val sy = y
                                    val pts = DoubleArray(12)
                                    for (i in 0..4) { x += shift(); y += shift(); pts[2 * i] = x; pts[2 * i + 1] = y }
                                    if (Math.abs(x - sx) > Math.abs(y - sy)) { x += shift(); y = sy } else { x = sx; y += shift() }
                                    pts[10] = x; pts[11] = y
                                    curve(*pts.copyOfRange(0, 6)); curve(*pts.copyOfRange(6, 12))
                                }
                                else -> throw IllegalStateException("Unknown op: 12 $op")
                            }
                        }
                        else -> throw IllegalStateException("Unknown op: $op")
                    }
                } else if (op < 247) stack.add((op - 139).toDouble())
                else if (op < 251) stack.add(((op - 247) * 256 + u8() + 108).toDouble())
                else if (op < 255) stack.add((-(op - 251) * 256 - u8() - 108).toDouble())
                else stack.add(((u8() shl 24) or (u8() shl 16) or (u8() shl 8) or u8()) / 65536.0)
            }
            depth--
        }
        parse(str.first, str.last + 1)
        if (open) path.add("closePath" to DoubleArray(0))
        return path
    }
}
