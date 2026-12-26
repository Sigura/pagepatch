package com.pagepatch.render

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File

/**
 * [block]'s render, or null after logging why it failed: a page the renderer can't read throws its own exceptions,
 * a bitmap too large for memory OutOfMemoryError. Cancellation passes through.
 */
inline fun <T> renderOrNull(what: String, block: () -> T): T? = try {
    block()
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: OutOfMemoryError) {
    android.util.Log.w("Pagepatch", "$what didn't fit in memory", e)
    null
} catch (e: RuntimeException) {
    android.util.Log.w("Pagepatch", "$what failed", e)
    null
}

/** Page pixels. The viewer talks only to this interface, so tests can count and fake the renders. */
interface PageRenderer : Closeable {
    val pageCount: Int

    /** Width and height of a page in points, rotated and cropped as [render] draws it. */
    fun pageSize(pageIndex: Int): Pair<Double, Double>

    /**
     * The whole page in a new `width`×`height` ARGB bitmap, white under the page. The page is scaled to fill the
     * bitmap, rotated by its /Rotate and cropped to its crop box, the frame of core's `pageToPixels`.
     */
    fun render(pageIndex: Int, width: Int, height: Int): Bitmap

    /**
     * Part of the page at `scale` pixels per point in a new `width`×`height` bitmap: page pixel (`left`, `top`) of
     * that frame at the bitmap's top-left corner. This one renders the whole page and cuts the part out.
     */
    fun renderRegion(pageIndex: Int, pageWidth: Int, pageHeight: Int, left: Int, top: Int, width: Int, height: Int): Bitmap {
        val whole = render(pageIndex, pageWidth, pageHeight)
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        out.eraseColor(android.graphics.Color.WHITE)
        android.graphics.Canvas(out).drawBitmap(whole, -left.toFloat(), -top.toFloat(), null)
        whole.recycle()
        return out
    }
}

/** PdfRenderer over a private file copy. PdfRenderer allows one open page at a time, so calls are serialised. */
class PdfPageRenderer(file: File) : PageRenderer {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try {
        PdfRenderer(fd)
    } catch (e: Exception) {
        fd.close()
        throw e
    }

    override val pageCount: Int get() = renderer.pageCount

    @Synchronized
    override fun pageSize(pageIndex: Int): Pair<Double, Double> =
        renderer.openPage(pageIndex).use { it.width.toDouble() to it.height.toDouble() }

    @Synchronized
    override fun render(pageIndex: Int, width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        renderer.openPage(pageIndex).use { page ->
            // No matrix: PdfRenderer scales its page, already rotated and cropped, to the bitmap.
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
        return bitmap
    }

    @Synchronized
    override fun renderRegion(pageIndex: Int, pageWidth: Int, pageHeight: Int, left: Int, top: Int, width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        renderer.openPage(pageIndex).use { page ->
            // The page in points, already rotated and cropped, scaled to the full frame, then shifted to the part.
            val m = android.graphics.Matrix()
            m.setScale(pageWidth.toFloat() / page.width, pageHeight.toFloat() / page.height)
            m.postTranslate(-left.toFloat(), -top.toFloat())
            page.render(bitmap, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
        return bitmap
    }

    @Synchronized
    override fun close() {
        renderer.close()
        fd.close()
    }
}
