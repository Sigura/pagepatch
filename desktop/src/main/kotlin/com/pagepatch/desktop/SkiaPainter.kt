package com.pagepatch.desktop

import com.pagepatch.core.Matrix
import com.pagepatch.core.render.DrawCommand
import com.pagepatch.core.render.DrawPath
import com.pagepatch.core.render.PageDrawing
import com.pagepatch.core.viewer.pageToPixels
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterMipmap
import org.jetbrains.skia.FilterMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.MipmapMode
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PaintMode
import org.jetbrains.skia.PaintStrokeCap
import org.jetbrains.skia.PaintStrokeJoin
import org.jetbrains.skia.Path
import org.jetbrains.skia.PathEffect
import org.jetbrains.skia.PathFillMode
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

private fun skMatrix(m: Matrix) = Matrix33(m[0].toFloat(), m[2].toFloat(), m[4].toFloat(), m[1].toFloat(), m[3].toFloat(), m[5].toFloat(), 0f, 0f, 1f)

private fun skPath(p: DrawPath, evenOdd: Boolean): Path {
    val out = Path()
    out.fillMode = if (evenOdd) PathFillMode.EVEN_ODD else PathFillMode.WINDING
    var j = 0
    val pts = p.pts
    for (op in p.ops) when (op) {
        DrawPath.MOVE -> { out.moveTo(pts[j].toFloat(), pts[j + 1].toFloat()); j += 2 }
        DrawPath.LINE -> { out.lineTo(pts[j].toFloat(), pts[j + 1].toFloat()); j += 2 }
        DrawPath.CURVE -> {
            out.cubicTo(pts[j].toFloat(), pts[j + 1].toFloat(), pts[j + 2].toFloat(), pts[j + 3].toFloat(), pts[j + 4].toFloat(), pts[j + 5].toFloat())
            j += 6
        }
        else -> out.closePath()
    }
    return out
}

private fun skImage(c: DrawCommand.Image): Image {
    // Little-endian ARGB ints are the bytes B, G, R, A.
    val buf = ByteBuffer.allocate(c.pixels.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    buf.asIntBuffer().put(c.pixels)
    return Image.makeRaster(ImageInfo(c.width, c.height, ColorType.BGRA_8888, ColorAlphaType.UNPREMUL), buf.array(), c.width * 4)
}

/** Draws a page's commands onto a Skia canvas whose matrix maps page space to pixels. */
private fun paintCommands(canvas: org.jetbrains.skia.Canvas, drawing: PageDrawing) {
    val base = canvas.saveCount
    for (c in drawing.commands) when (c) {
        DrawCommand.Save -> canvas.save()
        DrawCommand.Restore -> if (canvas.saveCount > base) canvas.restore()
        is DrawCommand.Clip -> canvas.clipPath(skPath(c.path, c.evenOdd).transform(skMatrix(c.matrix)), true)
        is DrawCommand.Fill -> {
            canvas.save()
            canvas.concat(skMatrix(c.matrix))
            canvas.drawPath(skPath(c.path, c.evenOdd), Paint().apply { color = c.argb; isAntiAlias = true })
            canvas.restore()
        }
        is DrawCommand.Stroke -> {
            val s = c.style
            val paint = Paint().apply {
                color = c.argb
                isAntiAlias = true
                mode = PaintMode.STROKE
                strokeWidth = s.width.toFloat()
                strokeCap = when (s.cap) { 1 -> PaintStrokeCap.ROUND; 2 -> PaintStrokeCap.SQUARE; else -> PaintStrokeCap.BUTT }
                strokeJoin = when (s.join) { 1 -> PaintStrokeJoin.ROUND; 2 -> PaintStrokeJoin.BEVEL; else -> PaintStrokeJoin.MITER }
                strokeMiter = s.miter.toFloat()
                val dash = s.dash.filter { it >= 0 }
                if (dash.isNotEmpty() && dash.any { it > 0 }) {
                    val even = if (dash.size % 2 == 1) dash + dash else dash
                    pathEffect = PathEffect.makeDash(even.map { it.toFloat() }.toFloatArray(), s.phase.toFloat())
                }
            }
            canvas.save()
            canvas.concat(skMatrix(c.matrix))
            canvas.drawPath(skPath(c.path, false), paint)
            canvas.restore()
        }
        is DrawCommand.Image -> {
            val img = skImage(c)
            canvas.save()
            canvas.concat(skMatrix(c.matrix))
            val sampling: SamplingMode = if (c.smooth) FilterMipmap(FilterMode.LINEAR, MipmapMode.LINEAR) else FilterMipmap(FilterMode.NEAREST, MipmapMode.NONE)
            val r = org.jetbrains.skia.Rect.makeWH(c.width.toFloat(), c.height.toFloat())
            canvas.drawImageRect(img, r, r, sampling, null, true)
            canvas.restore()
            img.close()
        }
    }
    canvas.restoreToCount(base)
}

/** The page at `scale` pixels per point, rotated and cropped like `pageToPixels`, on white. */
fun renderPage(drawing: PageDrawing, scale: Double): Image {
    val v = drawing.view
    val w = v[2] - v[0]
    val h = v[3] - v[1]
    val sideways = drawing.rotate == 90 || drawing.rotate == 270
    val pw = maxOf(1, Math.round((if (sideways) h else w) * scale).toInt())
    val ph = maxOf(1, Math.round((if (sideways) w else h) * scale).toInt())
    val surface = Surface.makeRasterN32Premul(pw, ph)
    val canvas = surface.canvas
    canvas.clear(-0x1)
    canvas.setMatrix(skMatrix(pageToPixels(com.pagepatch.core.Rect(v[0], v[1], v[2], v[3]), drawing.rotate.toDouble(), scale)))
    paintCommands(canvas, drawing)
    val image = surface.makeImageSnapshot()
    surface.close()
    return image
}
