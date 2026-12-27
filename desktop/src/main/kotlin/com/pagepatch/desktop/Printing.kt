package com.pagepatch.desktop

import androidx.compose.ui.graphics.toAwtImage
import com.pagepatch.PrintJob
import com.pagepatch.logWarning
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.print.PageFormat
import java.awt.print.Pageable
import java.awt.print.Paper
import java.awt.print.Printable
import java.awt.print.PrinterException
import java.awt.print.PrinterJob
import java.io.File
import java.nio.file.Files

/** Pixels per point for printed pages: 200 dpi, sharp on paper without huge images. */
private const val PRINT_SCALE = 200.0 / 72.0

/**
 * Each page of `job` on its own sheet, the page's size and orientation, drawn by core's renderer: the printer
 * list and settings come from the system's print dialog (CUPS). The pages print on their own thread; `failed`
 * hears of an error.
 */
fun printPdf(job: PrintJob, failed: (String) -> Unit) {
    val file = Files.createTempFile("pagepatch-print", ".pdf").toFile().apply { deleteOnExit() }
    file.writeBytes(job.bytes)
    val renderer = SkiaPageRenderer(file)
    val printer = PrinterJob.getPrinterJob()
    printer.jobName = job.name
    printer.setPageable(PdfPages(renderer, printer))
    if (!printer.printDialog()) {
        renderer.close()
        file.delete()
        return
    }
    Thread({
        try {
            printer.print()
        } catch (e: PrinterException) {
            logWarning("Printing ${job.name} failed", e)
            failed(e.message ?: e.toString())
        } finally {
            renderer.close()
            file.delete()
        }
    }, "pagepatch-print").apply { isDaemon = false }.start()
}

private class PdfPages(private val renderer: SkiaPageRenderer, private val printer: PrinterJob) : Pageable {
    override fun getNumberOfPages(): Int = renderer.pageCount

    // The sheet takes the page's size; the printer's own margins stay as the default format has them.
    override fun getPageFormat(pageIndex: Int): PageFormat {
        val (w, h) = renderer.pageSize(pageIndex)
        val format = printer.defaultPage()
        val paper = Paper()
        val portrait = h >= w
        val (pw, ph) = if (portrait) w to h else h to w
        paper.setSize(pw, ph)
        paper.setImageableArea(0.0, 0.0, pw, ph)
        format.paper = paper
        format.orientation = if (portrait) PageFormat.PORTRAIT else PageFormat.LANDSCAPE
        return format
    }

    override fun getPrintable(pageIndex: Int): Printable = Printable { g: Graphics, format: PageFormat, index: Int ->
        if (index >= renderer.pageCount) return@Printable Printable.NO_SUCH_PAGE
        val (w, h) = renderer.pageSize(index)
        val image = renderer.render(index, (w * PRINT_SCALE).toInt().coerceAtLeast(1), (h * PRINT_SCALE).toInt().coerceAtLeast(1)).toAwtImage()
        val g2 = g as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        // Fit the page into what the printer can reach, centred, keeping its shape.
        val k = minOf(format.imageableWidth / w, format.imageableHeight / h)
        val dw = w * k
        val dh = h * k
        val x = format.imageableX + (format.imageableWidth - dw) / 2
        val y = format.imageableY + (format.imageableHeight - dh) / 2
        g2.drawImage(image, x.toInt(), y.toInt(), dw.toInt(), dh.toInt(), null)
        Printable.PAGE_EXISTS
    }
}
