package com.pagepatch.core.model

import com.pagepatch.core.Rect
import com.pagepatch.core.unionRect

/** Port of model/group.ts. */
class LineInternal(
    val runs: List<RunInternal>,
    val bbox: Rect,
    val baseline: Double,
    val x0: Double,
    val x1: Double,
    val size: Double,
    val angle: Double,
    val text: String,
)

class BoxInternal(
    val id: String,
    val lines: List<LineInternal>,
    val runs: List<RunInternal>,
    val bbox: Rect,
    val lineHeight: Double,
    val align: String,
    val text: String,
    val size: Double,
    val angle: Double,
    /** Rotated or vertical boxes can be moved or deleted but not reflowed. */
    val axisAligned: Boolean,
)

private const val ANGLE_EPS = 0.01

/** Math.round: halves round up; NaN stays NaN; -0.0 becomes 0.0 so the result works as a JS Map key. */
fun jsRound(x: Double): Double {
    if (x.isNaN() || x.isInfinite()) return x
    var v = Math.ceil(x)
    if (v - 0.5 > x) v -= 1.0
    return v + 0.0
}

/** A JS sort comparator result as a Java one: NaN counts as equal. */
fun jsCmp(d: Double): Int = if (d < 0) -1 else if (d > 0) 1 else 0

/** `a || b` for numbers. */
fun jsOr(a: Double, b: () -> Double): Double = if (a != 0.0 && !a.isNaN()) a else b()

private fun angleKey(angle: Double) = jsRound(angle / ANGLE_EPS)

/** Rotates a point into the run's baseline frame so grouping works for any text direction. */
private fun toFrame(angle: Double, x: Double, y: Double): DoubleArray {
    val c = StrictMath.cos(-angle)
    val s = StrictMath.sin(-angle)
    return doubleArrayOf(x * c - y * s, x * s + y * c)
}

private val JS_TRIM = Regex("^[${com.pagepatch.core.fonts.JS_S}]+|[${com.pagepatch.core.fonts.JS_S}]+$")

/** String.prototype.trim: JS whitespace and line terminators. */
fun jsTrim(s: String) = s.replace(JS_TRIM, "")

private fun joinLineText(runs: List<RunInternal>, angle: Double, size: Double): String {
    val text = StringBuilder()
    var prevEnd: Double? = null
    for (r in runs) {
        val sx = toFrame(angle, r.origin[0], r.origin[1])[0]
        val ex = toFrame(angle, r.end[0], r.end[1])[0]
        if (prevEnd != null && sx - prevEnd > 0.2 * size && !text.endsWith(" ") && !r.text.startsWith(" ")) text.append(' ')
        text.append(r.text)
        prevEnd = ex
    }
    return text.toString()
}

private class LineItem(val r: RunInternal, val x0: Double, val x1: Double, val y: Double)

private class OpenLine(val items: MutableList<LineItem>, val y: Double, var x0: Double, var x1: Double, var size: Double)

fun groupLines(runs: List<RunInternal>): List<LineInternal> {
    val visible = runs.filter { it.state.render != 3.0 && jsTrim(it.text) != "" && it.userSize > 0.5 }
    val byAngle = LinkedHashMap<Double, MutableList<RunInternal>>()
    for (r in visible) byAngle.getOrPut(angleKey(r.angle)) { ArrayList() }.add(r)
    val lines = ArrayList<LineInternal>()
    for (group in byAngle.values) {
        val angle = group[0].angle
        val items = group
            .map { r ->
                val p0 = toFrame(angle, r.origin[0], r.origin[1])
                val p1 = toFrame(angle, r.end[0], r.end[1])
                LineItem(r, p0[0], p1[0], p0[1])
            }
            .sortedWith { a, b -> jsCmp(jsOr(b.y - a.y) { a.x0 - b.x0 }) }
        val open = ArrayList<OpenLine>()
        for (it in items) {
            val size = it.r.userSize
            var target: OpenLine? = null
            for (l in open) {
                if (Math.abs(l.y - it.y) > 0.3 * Math.max(size, l.size)) continue
                val gap = it.x0 - l.x1
                if (gap > 1.0 * Math.max(size, l.size) || gap < -0.5 * size) continue
                target = l
                break
            }
            if (target == null) {
                target = OpenLine(ArrayList(), it.y, it.x0, it.x1, size)
                open.add(target)
            }
            target.items.add(it)
            target.x0 = Math.min(target.x0, it.x0)
            target.x1 = Math.max(target.x1, it.x1)
            target.size = Math.max(target.size, size)
        }
        for (l in open) {
            val sorted = l.items.sortedWith { a, b -> jsCmp(a.x0 - b.x0) }.map { it.r }
            lines.add(
                LineInternal(
                    runs = sorted,
                    bbox = sorted.map { it.bbox }.reduce(::unionRect),
                    baseline = l.y,
                    x0 = l.x0,
                    x1 = l.x1,
                    size = l.size,
                    angle = angle,
                    text = joinLineText(sorted, angle, l.size),
                ),
            )
        }
    }
    return lines
}

private fun maxOf(vals: List<Double>): Double = vals.fold(Double.NEGATIVE_INFINITY) { a, b -> Math.max(a, b) }
private fun minOf(vals: List<Double>): Double = vals.fold(Double.POSITIVE_INFINITY) { a, b -> Math.min(a, b) }

fun groupBoxes(lines: List<LineInternal>): List<BoxInternal> {
    val sorted = lines.sortedWith { a, b ->
        jsCmp(jsOr(angleKey(a.angle) - angleKey(b.angle)) { jsOr(b.baseline - a.baseline) { a.x0 - b.x0 } })
    }
    val boxes = ArrayList<MutableList<LineInternal>>()
    for (line in sorted) {
        var joined = false
        for (box in boxes) {
            val last = box[box.size - 1]
            if (angleKey(last.angle) != angleKey(line.angle)) continue
            val ratio = line.size / last.size
            if (ratio < 0.8 || ratio > 1.25) continue
            val dy = last.baseline - line.baseline
            val ref = Math.max(line.size, last.size)
            if (dy < 0.7 * ref || dy > 1.9 * ref) continue
            if (box.size >= 2) {
                val prevDy = box[box.size - 2].baseline - last.baseline
                if (Math.abs(dy - prevDy) > 0.35 * ref) continue
            }
            val bx0 = minOf(box.map { it.x0 })
            val bx1 = maxOf(box.map { it.x1 })
            val overlap = Math.min(bx1, line.x1) - Math.max(bx0, line.x0)
            if (overlap < 0.3 * Math.min(bx1 - bx0, line.x1 - line.x0)) continue
            box.add(line)
            joined = true
            break
        }
        if (!joined) boxes.add(arrayListOf(line))
    }
    return boxes.map { toBox(it) }
}

fun toBox(lines: List<LineInternal>): BoxInternal {
    val runs = lines.flatMap { it.runs }
    val angle = lines[0].angle
    val size = maxOf(lines.map { it.size })
    var lineHeight = size * 1.2
    if (lines.size > 1) lineHeight = (lines[0].baseline - lines[lines.size - 1].baseline) / (lines.size - 1)
    var align = "left"
    if (lines.size > 1) {
        val tol = Math.max(1.0, size * 0.15)
        fun spread(vals: List<Double>) = maxOf(vals) - minOf(vals)
        val lefts = lines.map { it.x0 }
        val rights = lines.map { it.x1 }
        val centers = lines.map { (it.x0 + it.x1) / 2 }
        val bodyRights = rights.dropLast(1)
        if (spread(lefts) <= tol) align = if (lines.size >= 3 && spread(bodyRights) <= tol && spread(rights) > tol) "justify" else "left"
        else if (spread(centers) <= tol) align = "center"
        else if (spread(rights) <= tol) align = "right"
    }
    return BoxInternal(
        id = "b-${runs[0].id}",
        lines = lines,
        runs = runs,
        bbox = lines.map { it.bbox }.reduce(::unionRect),
        lineHeight = lineHeight,
        align = align,
        text = lines.joinToString("\n") { it.text },
        size = size,
        angle = angle,
        axisAligned = Math.abs(angle) < ANGLE_EPS,
    )
}
