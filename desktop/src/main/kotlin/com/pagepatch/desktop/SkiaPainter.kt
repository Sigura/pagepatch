package com.pagepatch.desktop

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.pagepatch.core.Matrix
import com.pagepatch.core.PdfError
import com.pagepatch.core.loadPdf
import com.pagepatch.core.render.PageDrawer
import com.pagepatch.document.RenderGuard
import com.pagepatch.logWarning
import com.pagepatch.render.PageRenderer
import com.pagepatch.core.mul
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
import java.io.File
import java.io.IOException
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

/**
 * Part of the page drawn at `pageWidth`×`pageHeight` pixels, rotated and cropped like `pageToPixels`, in a new
 * `width`×`height` image on white: page pixel (`left`, `top`) at its top-left corner.
 */
fun renderPart(drawing: PageDrawing, pageWidth: Int, pageHeight: Int, left: Int, top: Int, width: Int, height: Int): Image {
    val v = drawing.view
    val sideways = drawing.rotate == 90 || drawing.rotate == 270
    val ptWidth = if (sideways) v[3] - v[1] else v[2] - v[0]
    val ptHeight = if (sideways) v[2] - v[0] else v[3] - v[1]
    val toFrame = doubleArrayOf(pageWidth / ptWidth, 0.0, 0.0, pageHeight / ptHeight, -left.toDouble(), -top.toDouble())
    val surface = Surface.makeRasterN32Premul(maxOf(1, width), maxOf(1, height))
    val canvas = surface.canvas
    canvas.clear(-0x1)
    canvas.setMatrix(skMatrix(mul(pageToPixels(com.pagepatch.core.Rect(v[0], v[1], v[2], v[3]), drawing.rotate.toDouble(), 1.0), toFrame)))
    paintCommands(canvas, drawing)
    val image = surface.makeImageSnapshot()
    surface.close()
    return image
}

/** The bundled and system fonts, listed once for every open file. */
val desktopFonts: DesktopFonts by lazy { DesktopFonts() }

/**
 * Page pixels from core's drawer and Skia, over the private copy the opener writes. The drawer's caches are not
 * shared between threads, so calls are serialised; the last few pages' drawings are kept for scrolling back.
 */
class SkiaPageRenderer(file: File) : PageRenderer {
    private val doc = try {
        loadPdf(file.readBytes()).doc
    } catch (e: PdfError) {
        // The opener's word for a file the renderer can't read either, as PdfRenderer says it.
        throw IOException(e.message ?: e.code.name, e)
    }
    private val drawer = PageDrawer(doc, desktopFonts, JpegDecoder)
    private val drawings = object : LinkedHashMap<Int, PageDrawing>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, PageDrawing>) = size > KEPT_DRAWINGS
    }

    override val pageCount: Int = doc.pageCount()

    @Synchronized
    override fun pageSize(pageIndex: Int): Pair<Double, Double> {
        val page = doc.page(pageIndex)
        val cb = page.cropBox()
        val r = ((page.rotation().toInt() % 360) + 360) % 360
        return if (r == 90 || r == 270) cb[3] to cb[2] else cb[2] to cb[3]
    }

    @Synchronized
    private fun drawing(pageIndex: Int): PageDrawing = drawings.getOrPut(pageIndex) {
        drawer.draw(pageIndex).also { d -> d.warnings.forEach { logWarning("page ${pageIndex + 1}: $it") } }
    }

    override fun render(pageIndex: Int, width: Int, height: Int): ImageBitmap = renderRegion(pageIndex, width, height, 0, 0, width, height)

    @Synchronized
    override fun renderRegion(pageIndex: Int, pageWidth: Int, pageHeight: Int, left: Int, top: Int, width: Int, height: Int): ImageBitmap =
        renderPart(drawing(pageIndex), pageWidth, pageHeight, left, top, width, height).toComposeImageBitmap()

    @Synchronized
    override fun close() {
        drawings.clear()
    }

    private companion object {
        const val KEPT_DRAWINGS = 6
    }
}

/** Skia draws in the JVM: a broken page throws an exception the viewer shows, it can't take the process down. */
object InProcessGuard : RenderGuard {
    override fun key(bytes: ByteArray): String = ""
    override fun isCrashed(key: String): Boolean = false
    override fun <T> guard(key: String, block: () -> T): T = block()
    override fun forget(key: String) = Unit
}
