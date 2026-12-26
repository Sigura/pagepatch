package com.pagepatch.document

import android.graphics.Bitmap
import com.pagepatch.core.PdfError
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.FontCache
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.pdf.saveClassic
import com.pagepatch.core.viewer.DocumentText
import com.pagepatch.core.viewer.Navigation
import com.pagepatch.core.viewer.PageGeometry
import com.pagepatch.core.viewer.Quad
import com.pagepatch.core.viewer.imageAreas
import com.pagepatch.crash.PdfGuard
import com.pagepatch.render.PageRenderer
import com.pagepatch.render.PdfPageRenderer
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * An open document: core's parsed file for text, links and image areas, and a renderer for pixels. Core's
 * objects are not thread-safe, so everything that reads `doc` runs on one thread, the viewer's core dispatcher.
 */
class ViewerDocument(
    val name: String,
    val doc: PdfDocument,
    val renderer: PageRenderer,
    private val privateCopy: File?,
) : Closeable {
    val pageCount: Int = doc.pages().size
    val geometry: List<PageGeometry> = PageGeometry.of(doc)
    val navigation = Navigation(doc)
    val text = DocumentText(doc)
    private val imageFonts = FontCache()
    private val areas = HashMap<Int, List<Quad>>()

    fun imageAreas(pageIndex: Int, checkCancel: () -> Unit): List<Quad> =
        areas.getOrPut(pageIndex) { imageAreas(doc, pageIndex, imageFonts, checkCancel) }

    /** Set by `close`; read on the thread that closes, the render thread. */
    var isClosed = false
        private set

    override fun close() {
        isClosed = true
        renderer.close()
        privateCopy?.delete()
    }
}

sealed interface OpenResult {
    class Opened(val document: ViewerDocument) : OpenResult
    data object NeedsPassword : OpenResult
    data object WrongPassword : OpenResult
    class Damaged(val reason: String) : OpenResult
    /** The file crashed the renderer last time (see [com.pagepatch.crash.PdfGuard]); [key] names it there. */
    class CrashedBefore(val key: String) : OpenResult
}

/** Each call of [inner] runs with the guard's marker for the file [key] names. */
private class GuardedRenderer(private val inner: PageRenderer, private val key: String) : PageRenderer {
    override val pageCount: Int get() = inner.pageCount
    override fun render(pageIndex: Int, width: Int, height: Int): Bitmap = PdfGuard.guard(key) { inner.render(pageIndex, width, height) }
    override fun renderRegion(pageIndex: Int, pageWidth: Int, pageHeight: Int, left: Int, top: Int, width: Int, height: Int): Bitmap =
        PdfGuard.guard(key) { inner.renderRegion(pageIndex, pageWidth, pageHeight, left, top, width, height) }
    override fun close() = PdfGuard.guard(key) { inner.close() }
}

/**
 * Opens a PDF from its bytes. The renderer gets a private copy of the file, decrypted when the source is
 * encrypted, so it never needs the password and never reads the source again.
 */
class DocumentOpener(
    private val copyDir: File,
    private val rendererFactory: (File) -> PageRenderer = ::PdfPageRenderer,
) {
    fun open(name: String, bytes: ByteArray, password: String?): OpenResult {
        val loaded = try {
            loadPdf(bytes, password)
        } catch (e: PdfError) {
            return when (e.code) {
                PdfError.Code.ENCRYPTED -> OpenResult.NeedsPassword
                PdfError.Code.BAD_PASSWORD -> OpenResult.WrongPassword
                else -> OpenResult.Damaged(e.message ?: e.code.name)
            }
        }
        copyDir.mkdirs()
        val copy = File.createTempFile("open-", ".pdf", copyDir)
        try {
            val rendered = if (loaded.decrypted) loaded.doc.saveClassic() else bytes
            val key = PdfGuard.key(rendered)
            if (PdfGuard.isCrashed(key)) {
                copy.delete()
                return OpenResult.CrashedBefore(key)
            }
            copy.writeBytes(rendered)
            val renderer = GuardedRenderer(PdfGuard.guard(key) { rendererFactory(copy) }, key)
            if (renderer.pageCount != loaded.doc.pages().size) {
                renderer.close()
                copy.delete()
                return OpenResult.Damaged("The renderer reads ${renderer.pageCount} pages, the parser ${loaded.doc.pages().size}")
            }
            return OpenResult.Opened(ViewerDocument(name, loaded.doc, renderer, copy))
        } catch (e: IOException) {
            copy.delete()
            return OpenResult.Damaged(e.message ?: "The file could not be read")
        } catch (e: SecurityException) {
            // PdfRenderer's answer to a file it takes for encrypted.
            copy.delete()
            return OpenResult.Damaged(e.message ?: "The file could not be read")
        }
    }
}
