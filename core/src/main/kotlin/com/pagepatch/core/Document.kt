package com.pagepatch.core

import com.pagepatch.core.model.PageModel
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.core.pdf.saveClassic

/** Port of document.ts. `decryptedBytes`: set when the input was encrypted, so later steps never need the password. */
class PdfAnalysis(val pageCount: Int, val pages: List<PageModel>, val decrypted: Boolean, val decryptedBytes: ByteArray?)

fun analyzePdf(bytes: ByteArray, password: String? = null, checkCancel: () -> Unit = {}): PdfAnalysis {
    val loaded = loadPdf(bytes, password)
    val pages = analyzeDocument(loaded.doc, checkCancel = checkCancel).map { it.model }
    val decryptedBytes = if (loaded.decrypted) loaded.doc.saveClassic() else null
    return PdfAnalysis(pages.size, pages, loaded.decrypted, decryptedBytes)
}

/**
 * Empty pages of the given sizes in points, as the renderer reports them (rotated and cropped). The viewer lays out
 * and navigates a file core can't parse with these, while the renderer draws the real pages: no text, no links.
 */
fun blankPages(sizes: List<Pair<Double, Double>>): com.pagepatch.core.pdf.PdfDocument =
    createPdfDocument().also { doc -> sizes.forEach { (w, h) -> doc.addPage(w, h) } }
