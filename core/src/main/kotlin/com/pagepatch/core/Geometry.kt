package com.pagepatch.core

/** Port of shared/geometry.ts and pdf-core's math.ts. A Matrix is six numbers [a b c d e f]; a point is two. */
typealias Matrix = DoubleArray

data class Rect(val x0: Double, val y0: Double, val x1: Double, val y1: Double)

open class Color(val space: String, val values: List<Double>)

val IDENTITY: Matrix get() = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

/** m1 × m2 in PDF row-vector convention (apply m1 first, then m2). */
fun mul(m1: Matrix, m2: Matrix): Matrix = doubleArrayOf(
    m1[0] * m2[0] + m1[1] * m2[2],
    m1[0] * m2[1] + m1[1] * m2[3],
    m1[2] * m2[0] + m1[3] * m2[2],
    m1[2] * m2[1] + m1[3] * m2[3],
    m1[4] * m2[0] + m1[5] * m2[2] + m2[4],
    m1[4] * m2[1] + m1[5] * m2[3] + m2[5],
)

fun apply(m: Matrix, x: Double, y: Double): DoubleArray = doubleArrayOf(x * m[0] + y * m[2] + m[4], x * m[1] + y * m[3] + m[5])

fun invert(m: Matrix): Matrix? {
    val det = m[0] * m[3] - m[1] * m[2]
    if (Math.abs(det) < 1e-12) return null
    val a = m[3] / det
    val b = -m[1] / det
    val c = -m[2] / det
    val d = m[0] / det
    return doubleArrayOf(a, b, c, d, -(m[4] * a + m[5] * c), -(m[4] * b + m[5] * d))
}

fun translate(tx: Double, ty: Double): Matrix = doubleArrayOf(1.0, 0.0, 0.0, 1.0, tx, ty)

fun rectFromPoints(pts: List<DoubleArray>): Rect {
    var x0 = Double.POSITIVE_INFINITY
    var y0 = Double.POSITIVE_INFINITY
    var x1 = Double.NEGATIVE_INFINITY
    var y1 = Double.NEGATIVE_INFINITY
    for (p in pts) {
        val x = p[0]
        val y = p[1]
        if (x < x0) x0 = x
        if (y < y0) y0 = y
        if (x > x1) x1 = x
        if (y > y1) y1 = y
    }
    return Rect(x0, y0, x1, y1)
}

fun unionRect(a: Rect, b: Rect) = Rect(Math.min(a.x0, b.x0), Math.min(a.y0, b.y0), Math.max(a.x1, b.x1), Math.max(a.y1, b.y1))

fun rectW(r: Rect) = r.x1 - r.x0
fun rectH(r: Rect) = r.y1 - r.y0

/** V8's Math.hypot (max-scaled Kahan sum), which can differ from java.lang.Math.hypot in the last bit. */
fun jsHypot(vararg values: Double): Double {
    if (values.isEmpty()) return 0.0
    var max = 0.0
    var nan = false
    val abs = DoubleArray(values.size)
    for (i in values.indices) {
        val v = values[i]
        if (v.isNaN()) nan = true
        else {
            abs[i] = Math.abs(v)
            if (abs[i] > max) max = abs[i]
        }
    }
    if (max == Double.POSITIVE_INFINITY) return Double.POSITIVE_INFINITY
    if (nan) return Double.NaN
    if (max == 0.0) return 0.0
    var sum = 0.0
    var compensation = 0.0
    for (a in abs) {
        val n = a / max
        val summand = n * n - compensation
        val preliminary = sum + summand
        compensation = (preliminary - sum) - summand
        sum = preliminary
    }
    return Math.sqrt(sum) * max
}

/** Math.atan2 as V8 computes it (fdlibm). */
fun jsAtan2(y: Double, x: Double): Double = StrictMath.atan2(y, x)
