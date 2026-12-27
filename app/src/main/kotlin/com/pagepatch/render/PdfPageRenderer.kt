package com.pagepatch.render

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File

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
    override fun render(pageIndex: Int, width: Int, height: Int): ImageBitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        renderer.openPage(pageIndex).use { page ->
            // No matrix: PdfRenderer scales its page, already rotated and cropped, to the bitmap.
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
        return bitmap.asImageBitmap()
    }

    @Synchronized
    override fun renderRegion(pageIndex: Int, pageWidth: Int, pageHeight: Int, left: Int, top: Int, width: Int, height: Int): ImageBitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.WHITE)
        renderer.openPage(pageIndex).use { page ->
            // The page in points, already rotated and cropped, scaled to the full frame, then shifted to the part.
            val m = android.graphics.Matrix()
            m.setScale(pageWidth.toFloat() / page.width, pageHeight.toFloat() / page.height)
            m.postTranslate(-left.toFloat(), -top.toFloat())
            page.render(bitmap, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        }
        return bitmap.asImageBitmap()
    }

    @Synchronized
    override fun close() {
        renderer.close()
        fd.close()
    }
}
