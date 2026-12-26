package com.pagepatch.print

import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import com.pagepatch.core.PdfError
import com.pagepatch.core.arrangePdf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.IOException

/**
 * The print dialog's source: `bytes` are the document as Save writes it (edits and arrangement applied), with
 * `pageCount` pages. The pages a print range asks for are written as a PDF of their own, through `arrangePdf`.
 * The layout doesn't depend on the paper: the printer fits each PDF page to it.
 */
class PdfPrintAdapter(
    private val name: String,
    private val bytes: ByteArray,
    private val pageCount: Int,
    private val scope: CoroutineScope,
    private val core: CoroutineDispatcher,
    private val io: CoroutineDispatcher,
) : PrintDocumentAdapter() {
    override fun onLayout(oldAttributes: PrintAttributes?, newAttributes: PrintAttributes, cancel: CancellationSignal?, callback: LayoutResultCallback, extras: Bundle?) {
        if (cancel?.isCanceled == true) return callback.onLayoutCancelled()
        val info = PrintDocumentInfo.Builder(name).setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT).setPageCount(pageCount).build()
        callback.onLayoutFinished(info, oldAttributes == null)
    }

    override fun onWrite(pages: Array<PageRange>, destination: ParcelFileDescriptor, cancel: CancellationSignal?, callback: WriteResultCallback) {
        val job = scope.launch {
            try {
                val chosen = pageIndices(pages, pageCount)
                val all = chosen.size == pageCount
                val out = if (all) bytes else withContext(core) { arrangePdf(bytes, chosen.map { it to null }) }
                withContext(io) { FileOutputStream(destination.fileDescriptor).use { it.write(out) } }
                callback.onWriteFinished(if (all) arrayOf(PageRange.ALL_PAGES) else pages)
            } catch (e: CancellationException) {
                callback.onWriteCancelled()
                throw e
            } catch (e: PdfError) {
                callback.onWriteFailed(e.message)
            } catch (e: IOException) {
                callback.onWriteFailed(e.message)
            }
        }
        cancel?.setOnCancelListener { job.cancel() }
    }
}

/** The 0-based pages that print ranges name, in order and once each; `PageRange.ALL_PAGES` is every page. */
fun pageIndices(ranges: Array<PageRange>, pageCount: Int): List<Int> =
    ranges.flatMap { r -> (r.start.coerceAtLeast(0)..r.end.coerceAtMost(pageCount - 1)).toList() }.distinct().sorted()
