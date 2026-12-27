package com.pagepatch.core.render

import com.pagepatch.core.pdf.PdfArray
import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfName
import com.pagepatch.core.pdf.PdfNumber
import com.pagepatch.core.pdf.PdfObject
import com.pagepatch.core.pdf.PdfRawStream
import com.pagepatch.core.pdf.PdfStream
import com.pagepatch.core.pdf.PdfString
import com.pagepatch.core.pdf.getArray
import com.pagepatch.core.pdf.getNum
import com.pagepatch.core.pdf.numbers
import com.pagepatch.core.pdf.streamBytes

private fun clamp01(v: Double) = if (v.isNaN() || v < 0) 0.0 else if (v > 1) 1.0 else v
private fun byte(v: Double) = (clamp01(v) * 255 + 0.5).toInt()
internal fun rgb(r: Double, g: Double, b: Double): Int = (0xff shl 24) or (byte(r) shl 16) or (byte(g) shl 8) or byte(b)

/** A colour space reduced to what drawing needs: component count, the default colour and sRGB. ICC profiles are not applied. */
sealed class ColorSpace {
    abstract val comps: Int
    abstract fun toRgb(c: DoubleArray): Int
    open fun initial(): DoubleArray = DoubleArray(comps)
    /** The Decode array images use when they have none. */
    open fun defaultDecode(bpc: Int): DoubleArray = DoubleArray(comps * 2) { if (it % 2 == 0) 0.0 else 1.0 }

    object Gray : ColorSpace() {
        override val comps = 1
        override fun toRgb(c: DoubleArray) = rgb(c[0], c[0], c[0])
    }

    object Rgb : ColorSpace() {
        override val comps = 3
        override fun toRgb(c: DoubleArray) = rgb(c[0], c[1], c[2])
    }

    object Cmyk : ColorSpace() {
        override val comps = 4
        override fun initial() = doubleArrayOf(0.0, 0.0, 0.0, 1.0)
        override fun toRgb(c: DoubleArray): Int {
            val k = 1 - clamp01(c[3])
            return rgb((1 - clamp01(c[0])) * k, (1 - clamp01(c[1])) * k, (1 - clamp01(c[2])) * k)
        }
    }

    class Lab(private val white: DoubleArray, private val range: DoubleArray) : ColorSpace() {
        override val comps = 3
        override fun initial() = doubleArrayOf(0.0, 0.0.coerceIn(range[0], range[1]), 0.0.coerceIn(range[2], range[3]))
        override fun defaultDecode(bpc: Int) = doubleArrayOf(0.0, 100.0, range[0], range[1], range[2], range[3])
        override fun toRgb(c: DoubleArray): Int {
            fun g(x: Double) = if (x >= 6.0 / 29) x * x * x else 108.0 / 841 * (x - 4.0 / 29)
            val l = (c[0] + 16) / 116
            val x = white[0] * g(l + c[1] / 500)
            val y = white[1] * g(l)
            val z = white[2] * g(l - c[2] / 200)
            // XYZ (D65-ish white from the space) to linear sRGB, then the sRGB curve.
            fun gamma(v: Double) = if (v <= 0.0031308) 12.92 * v else 1.055 * Math.pow(v, 1 / 2.4) - 0.055
            return rgb(gamma(3.2406 * x - 1.5372 * y - 0.4986 * z), gamma(-0.9689 * x + 1.8758 * y + 0.0415 * z), gamma(0.0557 * x - 0.2040 * y + 1.0570 * z))
        }
    }

    class Indexed(val base: ColorSpace, private val hival: Int, private val lookup: ByteArray) : ColorSpace() {
        override val comps = 1
        override fun defaultDecode(bpc: Int) = doubleArrayOf(0.0, ((1 shl bpc) - 1).toDouble())
        private val table = IntArray(hival + 1) { i ->
            val n = base.comps
            val c = DoubleArray(n) { k -> ((lookup.getOrNull(i * n + k)?.toInt() ?: 0) and 0xff) / 255.0 }
            if (base is Lab) { c[0] *= 100; c[1] = c[1] * 255 - 128; c[2] = c[2] * 255 - 128 }
            base.toRgb(c)
        }
        override fun toRgb(c: DoubleArray): Int = table[Math.round(c[0]).toInt().coerceIn(0, hival)]
    }

    /** Separation and DeviceN: the tint transform into the alternate space. */
    class Tinted(override val comps: Int, private val alt: ColorSpace, private val fn: PdfFunction?, val none: Boolean) : ColorSpace() {
        override fun initial() = DoubleArray(comps) { 1.0 }
        override fun toRgb(c: DoubleArray): Int {
            val f = fn ?: return alt.toRgb(alt.initial())
            val out = f.eval(c)
            return alt.toRgb(if (out.size >= alt.comps) out else out.copyOf(alt.comps))
        }
    }

    /** A pattern space: fills with it are left out until patterns are drawn. */
    class Pattern(val under: ColorSpace?) : ColorSpace() {
        override val comps = under?.comps ?: 0
        override fun toRgb(c: DoubleArray) = under?.toRgb(c) ?: rgb(0.5, 0.5, 0.5)
    }

    companion object {
        fun device(name: String): ColorSpace? = when (name) {
            "DeviceGray", "G", "CalGray" -> Gray
            "DeviceRGB", "RGB", "CalRGB" -> Rgb
            "DeviceCMYK", "CMYK" -> Cmyk
            else -> null
        }

        /** `named`: the page's /ColorSpace resources, for a name that is not a device space. */
        fun parse(o: PdfObject?, named: PdfDict?, depth: Int = 0): ColorSpace? {
            if (o == null || depth > 8) return null
            if (o is PdfName) {
                val n = o.decodeText()
                device(n)?.let { return it }
                if (n == "Pattern") return Pattern(null)
                return parse(named?.lookup(n), null, depth + 1)
            }
            if (o !is PdfArray || o.size() == 0) return null
            val kind = (o.lookup(0) as? PdfName)?.decodeText() ?: return null
            return when (kind) {
                "CalGray" -> Gray
                "CalRGB" -> Rgb
                "Lab" -> {
                    val d = o.lookup(1) as? PdfDict
                    val wp = numbers(getArray(d, "WhitePoint")).takeIf { it.size == 3 } ?: doubleArrayOf(0.9505, 1.0, 1.089)
                    val range = numbers(getArray(d, "Range")).takeIf { it.size == 4 } ?: doubleArrayOf(-100.0, 100.0, -100.0, 100.0)
                    Lab(wp, range)
                }
                "ICCBased" -> {
                    val s = o.lookup(1) as? PdfStream
                    parse(s?.dict?.lookup("Alternate"), named, depth + 1)?.takeIf { it !is Pattern }
                        ?: when (getNum(s?.dict, "N", 3.0).toInt()) { 1 -> Gray; 4 -> Cmyk; else -> Rgb }
                }
                "Indexed", "I" -> {
                    val base = parse(o.lookup(1), named, depth + 1) ?: return null
                    val hival = (o.lookup(2) as? PdfNumber)?.value?.toInt()?.coerceIn(0, 255) ?: return null
                    val bytes = when (val l = o.lookup(3)) {
                        is PdfString -> l.asBytes()
                        is PdfHexString -> l.asBytes()
                        is PdfStream -> streamBytes(l)
                        else -> ByteArray(0)
                    }
                    Indexed(base, hival, bytes)
                }
                "Separation" -> {
                    val name = (o.lookup(1) as? PdfName)?.decodeText()
                    val alt = parse(o.lookup(2), named, depth + 1) ?: Gray
                    Tinted(1, alt, PdfFunction.parse(o.lookup(3)), name == "None")
                }
                "DeviceN" -> {
                    val names = o.lookup(1) as? PdfArray ?: return null
                    val alt = parse(o.lookup(2), named, depth + 1) ?: Gray
                    val none = (0 until names.size()).all { (names.lookup(it) as? PdfName)?.decodeText() == "None" }
                    Tinted(names.size(), alt, PdfFunction.parse(o.lookup(3)), none)
                }
                "Pattern" -> Pattern(if (o.size() > 1) parse(o.lookup(1), named, depth + 1) else null)
                else -> device(kind)
            }
        }
    }
}

/** PDF functions of types 0, 2, 3 and 4. */
abstract class PdfFunction(private val domain: DoubleArray, private val range: DoubleArray?) {
    protected abstract fun compute(x: DoubleArray): DoubleArray

    fun eval(input: DoubleArray): DoubleArray {
        val x = DoubleArray(domain.size / 2) { i -> (input.getOrNull(i) ?: 0.0).coerceIn(domain[2 * i], domain[2 * i + 1]) }
        val y = compute(x)
        val r = range ?: return y
        return DoubleArray(minOf(y.size, r.size / 2)) { i -> y[i].coerceIn(r[2 * i], r[2 * i + 1]) }
    }

    private class Sampled(domain: DoubleArray, range: DoubleArray, private val size: IntArray, private val encode: DoubleArray,
                          private val decode: DoubleArray, private val samples: DoubleArray, private val outs: Int) : PdfFunction(domain, range) {
        private val dom = domain
        // Multilinear interpolation over the sample grid.
        override fun compute(x: DoubleArray): DoubleArray {
            val m = size.size
            val e = DoubleArray(m) { i ->
                val d0 = dom[2 * i]; val d1 = dom[2 * i + 1]
                val t = if (d1 == d0) encode[2 * i] else encode[2 * i] + (x[i] - d0) * (encode[2 * i + 1] - encode[2 * i]) / (d1 - d0)
                t.coerceIn(0.0, (size[i] - 1).toDouble())
            }
            val out = DoubleArray(outs)
            for (corner in 0 until (1 shl m)) {
                var weight = 1.0
                var index = 0
                var stride = 1
                for (i in 0 until m) {
                    val lo = Math.floor(e[i]).toInt().coerceAtMost(size[i] - 1)
                    val frac = e[i] - lo
                    val hi = (corner shr i) and 1 == 1
                    val at = if (hi) minOf(lo + 1, size[i] - 1) else lo
                    weight *= if (hi) frac else 1 - frac
                    index += at * stride
                    stride *= size[i]
                }
                if (weight == 0.0) continue
                for (j in 0 until outs) out[j] += weight * (samples.getOrNull(index * outs + j) ?: 0.0)
            }
            return DoubleArray(outs) { j -> decode[2 * j] + out[j] * (decode[2 * j + 1] - decode[2 * j]) }
        }
    }

    private class Exponential(domain: DoubleArray, range: DoubleArray?, private val c0: DoubleArray, private val c1: DoubleArray, private val n: Double) : PdfFunction(domain, range) {
        override fun compute(x: DoubleArray): DoubleArray {
            val t = Math.pow(x[0], n)
            return DoubleArray(c0.size) { c0[it] + t * (c1[it] - c0[it]) }
        }
    }

    private class Stitching(private val dom: DoubleArray, range: DoubleArray?, private val fns: List<PdfFunction>, private val bounds: DoubleArray, private val encode: DoubleArray) : PdfFunction(dom, range) {
        override fun compute(x: DoubleArray): DoubleArray {
            val v = x[0]
            var k = 0
            while (k < bounds.size && v >= bounds[k]) k++
            val lo = if (k == 0) dom[0] else bounds[k - 1]
            val hi = if (k == bounds.size) dom[1] else bounds[k]
            val e0 = encode.getOrElse(2 * k) { 0.0 }
            val e1 = encode.getOrElse(2 * k + 1) { 1.0 }
            val t = if (hi == lo) e0 else e0 + (v - lo) * (e1 - e0) / (hi - lo)
            return fns[k].eval(doubleArrayOf(t))
        }
    }

    private class PostScript(domain: DoubleArray, range: DoubleArray, private val code: List<Any>) : PdfFunction(domain, range) {
        private val outs = range.size / 2
        override fun compute(x: DoubleArray): DoubleArray {
            val st = ArrayList<Double>()
            for (v in x) st.add(v)
            run(code, st, 0)
            val out = DoubleArray(outs)
            for (i in 0 until outs) out[outs - 1 - i] = st.removeLastOrNull() ?: 0.0
            return out
        }

        private fun run(ops: List<Any>, st: ArrayList<Double>, depth: Int) {
            if (depth > 50) return
            fun pop() = st.removeLastOrNull() ?: 0.0
            fun push(v: Double) { if (st.size < 1000) st.add(v) }
            fun b(v: Boolean) = if (v) 1.0 else 0.0
            var i = 0
            while (i < ops.size) {
                val op = ops[i++]
                if (op is Double) { push(op); continue }
                if (op is Block) {
                    // { a } { b } ifelse, or { a } if
                    val next = ops.getOrNull(i)
                    if (next is Block && ops.getOrNull(i + 1) == "ifelse") {
                        i += 2
                        run(if (pop() != 0.0) op.ops else next.ops, st, depth + 1)
                    } else if (next == "if") {
                        i += 1
                        if (pop() != 0.0) run(op.ops, st, depth + 1)
                    }
                    continue
                }
                when (op as String) {
                    "add" -> { val b2 = pop(); push(pop() + b2) }
                    "sub" -> { val b2 = pop(); push(pop() - b2) }
                    "mul" -> { val b2 = pop(); push(pop() * b2) }
                    "div" -> { val b2 = pop(); val a = pop(); push(if (b2 == 0.0) 0.0 else a / b2) }
                    "idiv" -> { val b2 = pop().toLong(); val a = pop().toLong(); push(if (b2 == 0L) 0.0 else (a / b2).toDouble()) }
                    "mod" -> { val b2 = pop().toLong(); val a = pop().toLong(); push(if (b2 == 0L) 0.0 else (a % b2).toDouble()) }
                    "neg" -> push(-pop())
                    "abs" -> push(Math.abs(pop()))
                    "ceiling" -> push(Math.ceil(pop()))
                    "floor" -> push(Math.floor(pop()))
                    "round" -> push(Math.floor(pop() + 0.5))
                    "truncate" -> { val v = pop(); push(if (v < 0) Math.ceil(v) else Math.floor(v)) }
                    "sqrt" -> push(Math.sqrt(Math.max(0.0, pop())))
                    "sin" -> push(Math.sin(Math.toRadians(pop())))
                    "cos" -> push(Math.cos(Math.toRadians(pop())))
                    "atan" -> { val den = pop(); val num = pop(); var a = Math.toDegrees(Math.atan2(num, den)); if (a < 0) a += 360; push(a) }
                    "exp" -> { val e = pop(); push(Math.pow(pop(), e)) }
                    "ln" -> push(Math.log(pop()))
                    "log" -> push(Math.log10(pop()))
                    "cvi" -> { val v = pop(); push(if (v < 0) Math.ceil(v) else Math.floor(v)) }
                    "cvr" -> {}
                    "dup" -> { val v = pop(); push(v); push(v) }
                    "pop" -> pop()
                    "exch" -> { val b2 = pop(); val a = pop(); push(b2); push(a) }
                    "copy" -> { val n = pop().toInt(); if (n in 1..st.size) { val from = st.size - n; for (k in 0 until n) push(st[from + k]) } }
                    "index" -> { val n = pop().toInt(); push(st.getOrNull(st.size - 1 - n) ?: 0.0) }
                    "roll" -> {
                        val j = pop().toInt(); val n = pop().toInt()
                        if (n in 1..st.size) {
                            val part = st.subList(st.size - n, st.size)
                            java.util.Collections.rotate(part, Math.floorMod(j, n))
                        }
                    }
                    "eq" -> { val b2 = pop(); push(b(pop() == b2)) }
                    "ne" -> { val b2 = pop(); push(b(pop() != b2)) }
                    "gt" -> { val b2 = pop(); push(b(pop() > b2)) }
                    "ge" -> { val b2 = pop(); push(b(pop() >= b2)) }
                    "lt" -> { val b2 = pop(); push(b(pop() < b2)) }
                    "le" -> { val b2 = pop(); push(b(pop() <= b2)) }
                    "and" -> { val b2 = pop().toLong(); push((pop().toLong() and b2).toDouble()) }
                    "or" -> { val b2 = pop().toLong(); push((pop().toLong() or b2).toDouble()) }
                    "xor" -> { val b2 = pop().toLong(); push((pop().toLong() xor b2).toDouble()) }
                    "not" -> { val v = pop(); push(if (v == 0.0 || v == 1.0) 1 - v else v.toLong().inv().toDouble()) }
                    "bitshift" -> { val s = pop().toInt(); val v = pop().toLong(); push((if (s >= 0) v shl s else v shr -s).toDouble()) }
                    "true" -> push(1.0)
                    "false" -> push(0.0)
                }
            }
        }

        class Block(val ops: List<Any>)

        companion object {
            fun parse(src: String): List<Any> {
                val tokens = Regex("[{}]|[^\\s{}]+").findAll(src).map { it.value }.toList()
                var i = 0
                fun block(): List<Any> {
                    val out = ArrayList<Any>()
                    while (i < tokens.size) {
                        val t = tokens[i++]
                        when {
                            t == "{" -> out.add(Block(block()))
                            t == "}" -> return out
                            else -> out.add(t.toDoubleOrNull() ?: t)
                        }
                    }
                    return out
                }
                // The program is one outer block.
                while (i < tokens.size && tokens[i] != "{") i++
                if (i < tokens.size) i++
                return block()
            }
        }
    }

    companion object {
        fun parse(o: PdfObject?, depth: Int = 0): PdfFunction? {
            if (depth > 8) return null
            if (o is PdfArray) {
                // An array of 1-output functions, one per output.
                val fns = (0 until o.size()).map { parse(o.lookup(it), depth + 1) ?: return null }
                return object : PdfFunction(doubleArrayOf(-1e30, 1e30), null) {
                    override fun compute(x: DoubleArray) = DoubleArray(fns.size) { fns[it].eval(x).getOrElse(0) { 0.0 } }
                }
            }
            val dict = when (o) { is PdfStream -> o.dict; is PdfDict -> o; else -> return null }
            val domain = numbers(getArray(dict, "Domain")).takeIf { it.size >= 2 } ?: doubleArrayOf(0.0, 1.0)
            val range = numbers(getArray(dict, "Range")).takeIf { it.size >= 2 }
            return try {
                when (getNum(dict, "FunctionType", -1.0).toInt()) {
                    0 -> {
                        val s = o as? PdfRawStream ?: return null
                        range ?: return null
                        val size = numbers(getArray(dict, "Size")).map { it.toInt().coerceAtLeast(1) }.toIntArray()
                        if (size.size != domain.size / 2) return null
                        val bps = getNum(dict, "BitsPerSample", 8.0).toInt()
                        val outs = range.size / 2
                        val encode = numbers(getArray(dict, "Encode")).takeIf { it.size == size.size * 2 }
                            ?: DoubleArray(size.size * 2) { if (it % 2 == 0) 0.0 else (size[it / 2] - 1).toDouble() }
                        val decode = numbers(getArray(dict, "Decode")).takeIf { it.size == range.size } ?: range
                        val data = streamBytes(s)
                        val count = size.fold(1) { a, b -> a * b } * outs
                        val max = (1L shl bps) - 1
                        val samples = DoubleArray(count) { k -> readBits(data, k.toLong() * bps, bps) / max.toDouble() }
                        Sampled(domain, range, size, encode, decode, samples, outs)
                    }
                    2 -> {
                        val c0 = numbers(getArray(dict, "C0")).takeIf { it.isNotEmpty() } ?: doubleArrayOf(0.0)
                        val c1 = numbers(getArray(dict, "C1")).takeIf { it.isNotEmpty() } ?: doubleArrayOf(1.0)
                        Exponential(domain, range, c0, c1, getNum(dict, "N", 1.0))
                    }
                    3 -> {
                        val arr = getArray(dict, "Functions") ?: return null
                        val fns = (0 until arr.size()).map { parse(arr.lookup(it), depth + 1) ?: return null }
                        if (fns.isEmpty()) return null
                        Stitching(domain, range, fns, numbers(getArray(dict, "Bounds")), numbers(getArray(dict, "Encode")))
                    }
                    4 -> {
                        val s = o as? PdfStream ?: return null
                        PostScript(domain, range ?: return null, PostScript.parse(String(streamBytes(s), Charsets.ISO_8859_1)))
                    }
                    else -> null
                }
            } catch (e: RuntimeException) {
                null
            }
        }
    }
}

/** `n` bits (up to 32) big-endian from bit offset `at`; 0 past the end. */
internal fun readBits(data: ByteArray, at: Long, n: Int): Long {
    if (n == 8) return ((data.getOrNull((at shr 3).toInt())?.toInt() ?: 0) and 0xff).toLong()
    var v = 0L
    var bit = at
    repeat(n) {
        val byteAt = (bit shr 3).toInt()
        val b = if (byteAt < data.size) (data[byteAt].toInt() shr (7 - (bit and 7).toInt())) and 1 else 0
        v = (v shl 1) or b.toLong()
        bit++
    }
    return v
}
