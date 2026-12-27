package com.pagepatch.core.render

import com.pagepatch.core.Matrix

/**
 * A path in its own coordinates: `ops` holds one of MOVE, LINE, CURVE, CLOSE per segment, `pts` the points they use
 * (MOVE and LINE one, CURVE three, CLOSE none) as x, y pairs.
 */
class DrawPath(val ops: ByteArray, val pts: DoubleArray) {
    val isEmpty: Boolean get() = ops.isEmpty()

    companion object {
        const val MOVE: Byte = 0
        const val LINE: Byte = 1
        const val CURVE: Byte = 2
        const val CLOSE: Byte = 3
    }
}

class PathBuilder {
    private var ops = ByteArray(16)
    private var pts = DoubleArray(32)
    private var nOps = 0
    private var nPts = 0
    var hasCurrent = false
        private set
    var startX = 0.0; private set
    var startY = 0.0; private set
    var lastX = 0.0; private set
    var lastY = 0.0; private set

    val isEmpty: Boolean get() = nOps == 0

    private fun op(o: Byte, vararg p: Double) {
        if (nOps == ops.size) ops = ops.copyOf(nOps * 2)
        if (nPts + p.size > pts.size) pts = pts.copyOf(maxOf(pts.size * 2, nPts + p.size))
        ops[nOps++] = o
        for (v in p) pts[nPts++] = v
    }

    fun moveTo(x: Double, y: Double) { op(DrawPath.MOVE, x, y); hasCurrent = true; startX = x; startY = y; lastX = x; lastY = y }
    fun lineTo(x: Double, y: Double) { if (!hasCurrent) return moveTo(x, y); op(DrawPath.LINE, x, y); lastX = x; lastY = y }
    fun curveTo(x1: Double, y1: Double, x2: Double, y2: Double, x3: Double, y3: Double) {
        if (!hasCurrent) moveTo(x1, y1)
        op(DrawPath.CURVE, x1, y1, x2, y2, x3, y3); lastX = x3; lastY = y3
    }
    fun close() { if (!hasCurrent) return; op(DrawPath.CLOSE); lastX = startX; lastY = startY }
    fun rect(x: Double, y: Double, w: Double, h: Double) { moveTo(x, y); lineTo(x + w, y); lineTo(x + w, y + h); lineTo(x, y + h); close() }

    /** Appends `path` mapped by `m`. */
    fun append(path: DrawPath, m: Matrix) {
        var j = 0
        fun px(i: Int) = path.pts[i] * m[0] + path.pts[i + 1] * m[2] + m[4]
        fun py(i: Int) = path.pts[i] * m[1] + path.pts[i + 1] * m[3] + m[5]
        for (o in path.ops) when (o) {
            DrawPath.MOVE -> { moveTo(px(j), py(j)); j += 2 }
            DrawPath.LINE -> { lineTo(px(j), py(j)); j += 2 }
            DrawPath.CURVE -> { curveTo(px(j), py(j), px(j + 2), py(j + 2), px(j + 4), py(j + 4)); j += 6 }
            else -> close()
        }
    }

    fun build(): DrawPath = DrawPath(ops.copyOf(nOps), pts.copyOf(nPts))
    fun clear() { nOps = 0; nPts = 0; hasCurrent = false }
}

class StrokeStyle(val width: Double, val cap: Int, val join: Int, val miter: Double, val dash: DoubleArray, val phase: Double)

/**
 * What a page paints, in order, for a backend to draw: each command carries the matrix from its own coordinates to
 * page space (default user space, y up). Colours are sRGB ARGB with the alpha already applied.
 */
sealed class DrawCommand {
    object Save : DrawCommand()
    object Restore : DrawCommand()
    class Clip(val path: DrawPath, val evenOdd: Boolean, val matrix: Matrix) : DrawCommand()
    class Fill(val path: DrawPath, val evenOdd: Boolean, val argb: Int, val matrix: Matrix) : DrawCommand()
    class Stroke(val path: DrawPath, val style: StrokeStyle, val argb: Int, val matrix: Matrix) : DrawCommand()

    /** `pixels`: ARGB (not premultiplied), rows top first; `matrix` maps pixel coordinates (x right, y down) to page space. */
    class Image(val width: Int, val height: Int, val pixels: IntArray, val matrix: Matrix, val smooth: Boolean) : DrawCommand()
}

/**
 * A page ready to draw. `view` is the crop box (x0, y0, x1, y1) and `rotate` the page's /Rotate, the frame of
 * `pageToPixels`; `warnings` lists what was left out (unsupported features, broken objects).
 */
class PageDrawing(val commands: List<DrawCommand>, val view: DoubleArray, val rotate: Int, val warnings: List<String>)
