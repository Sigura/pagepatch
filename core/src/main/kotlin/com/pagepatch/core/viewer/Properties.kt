package com.pagepatch.core.viewer

import com.pagepatch.core.pdf.PdfDict
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.PdfHexString
import com.pagepatch.core.pdf.PdfString

/** What the viewer's Properties shows of a file: its PDF version and the /Info entries it has (null when absent). */
class DocumentProperties(
    val pdfVersion: String,
    val title: String?,
    val author: String?,
    val subject: String?,
    val creator: String?,
    val producer: String?,
)

fun documentProperties(doc: PdfDocument): DocumentProperties {
    val info = doc.context.lookup(doc.context.trailerInfo.info) as? PdfDict
    fun text(key: String): String? = when (val o = info?.lookup(key)) {
        is PdfString -> o.decodeText()
        is PdfHexString -> o.decodeText()
        else -> null
    }?.trim()?.takeIf { it.isNotEmpty() }
    return DocumentProperties(doc.context.header.removePrefix("%PDF-").trim(), text("Title"), text("Author"), text("Subject"), text("Creator"), text("Producer"))
}
