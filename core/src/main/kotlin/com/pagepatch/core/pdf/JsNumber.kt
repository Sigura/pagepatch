package com.pagepatch.core.pdf

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** JavaScript number semantics the reference engine relies on: Number(), parseInt(), String(n) and pdf-lib's numberToString. */
object JsNumber {
    private val DECIMAL = Regex("[+-]?(\\d+\\.?\\d*|\\.\\d+)([eE][+-]?\\d+)?")

    /** Number(s) for the decimal strings the parsers build; null where JS gives NaN. */
    fun number(s: String): Double? {
        val t = s.trim()
        if (t.isEmpty()) return 0.0
        return if (DECIMAL.matches(t)) t.toDouble() else null
    }

    /** parseInt(s, 16) as stored into a Uint8Array: NaN becomes 0, values wrap modulo 256. */
    fun parseIntHex(s: String): Int {
        var i = 0
        while (i < s.length && s[i].isWhitespace()) i++
        var neg = false
        if (i < s.length && (s[i] == '+' || s[i] == '-')) { neg = s[i] == '-'; i++ }
        var v = 0
        var any = false
        while (i < s.length) {
            val d = Character.digit(s[i], 16)
            if (d < 0) break
            v = v * 16 + d
            any = true
            i++
        }
        if (!any) return 0
        return (if (neg) -v else v) and 0xff
    }

    /** String(n) in JavaScript (ECMAScript Number::toString). */
    fun toJsString(v: Double): String {
        if (v.isNaN()) return "NaN"
        if (v == 0.0) return "0"
        if (v.isInfinite()) return if (v > 0) "Infinity" else "-Infinity"
        if (v < 0) return "-" + toJsString(-v)
        if (v == Math.rint(v) && v < 1e15) return v.toLong().toString()
        val (digits, n) = shortest(v)
        val k = digits.length
        return when {
            n in k..21 -> digits + "0".repeat(n - k)
            n in 1..21 -> digits.substring(0, n) + "." + digits.substring(n)
            n in -5..0 -> "0." + "0".repeat(-n) + digits
            else -> {
                val e = n - 1
                val sign = if (e >= 0) "+" else "-"
                (if (k == 1) digits else digits[0] + "." + digits.substring(1)) + "e" + sign + Math.abs(e)
            }
        }
    }

    /** Shortest digit string that reads back as v, and the decimal exponent n with v = 0.digits × 10^n. */
    private fun shortest(v: Double): Pair<String, Int> {
        val exact = BigDecimal(v)
        // Distinct decimals of up to 15 significant digits never read back as the same normal double, so the first
        // rounding of the exact value that reads back as v is the shortest string (subnormals have fewer digits).
        val from = if (v >= java.lang.Double.MIN_NORMAL) 15 else 1
        for (p in from..17) {
            val r = exact.round(MathContext(p, RoundingMode.HALF_EVEN))
            // Next to a power of two the gap below v is half the gap above, so the nearest p-digit decimal can miss
            // while its neighbour reads back; V8 takes the nearest one that reads back.
            val unit = BigDecimal.ONE.scaleByPowerOfTen(-r.scale())
            val best = listOf(r, r.add(unit), r.subtract(unit))
                .filter { it.toDouble() == v }
                .minByOrNull { it.subtract(exact).abs() } ?: continue
            val t = best.stripTrailingZeros()
            return t.unscaledValue().toString() to t.precision() - t.scale()
        }
        val t = exact.stripTrailingZeros()
        return t.unscaledValue().toString() to t.precision() - t.scale()
    }

    /** pdf-lib's numberToString: String(n), with exponents written out in full. */
    fun pdfString(num: Double): String {
        val s = toJsString(num)
        if (Math.abs(num) < 1.0) {
            val idx = s.indexOf("e-")
            if (idx >= 0) {
                val e = s.substring(idx + 2).toInt()
                val negative = num < 0
                var n = if (negative) -num else num
                n *= Math.pow(10.0, (e - 1).toDouble())
                var out = "0." + "0".repeat(e - 1) + toJsString(n).substring(2)
                if (negative) out = "-$out"
                return out
            }
        } else {
            val idx = s.indexOf('+')
            if (idx >= 0) {
                var e = s.substring(idx + 1).toInt()
                if (e > 20) {
                    e -= 20
                    val n = num / Math.pow(10.0, e.toDouble())
                    return toJsString(n) + "0".repeat(e)
                }
            }
        }
        return s
    }
}
