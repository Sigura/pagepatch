package com.pagepatch.render

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import com.pagepatch.logWarning
import java.io.Closeable

/**
 * [block]'s render, or null after logging why it failed: a page the renderer can't read throws its own exceptions,
 * a bitmap too large for memory OutOfMemoryError. Cancellation passes through.
 */
inline fun <T> renderOrNull(what: String, block: () -> T): T? = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: OutOfMemoryError) {
    logWarning("$what didn't fit in memory", e)
    null
} catch (e: RuntimeException) {
    logWarning("$what failed", e)
    null
}

/** Page pixels. The viewer talks only to this interface, so tests can count and fake the renders. */
interface PageRenderer : Closeable {
    val pageCount: Int

    /** Width and height of a page in points, rotated and cropped as [render] draws it. */
    fun pageSize(pageIndex: Int): Pair<Double, Double>

    /**
     * The whole page in a new `width`×`height` ARGB image, white under the page. The page is scaled to fill the
     * image, rotated by its /Rotate and cropped to its crop box, the frame of core's `pageToPixels`.
     */
    fun render(pageIndex: Int, width: Int, height: Int): ImageBitmap

    /**
     * Part of the page at `scale` pixels per point in a new `width`×`height` image: page pixel (`left`, `top`) of
     * that frame at the image's top-left corner. This one renders the whole page and cuts the part out.
     */
    fun renderRegion(pageIndex: Int, pageWidth: Int, pageHeight: Int, left: Int, top: Int, width: Int, height: Int): ImageBitmap {
        val whole = render(pageIndex, pageWidth, pageHeight)
        val out = ImageBitmap(width, height)
        val canvas = Canvas(out)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), Paint().apply { color = Color.White })
        canvas.drawImage(whole, Offset(-left.toFloat(), -top.toFloat()), Paint())
        return out
    }
}
