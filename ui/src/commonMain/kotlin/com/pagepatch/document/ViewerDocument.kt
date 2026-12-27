package com.pagepatch.document

import androidx.compose.ui.graphics.ImageBitmap
import com.pagepatch.UiText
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
import com.pagepatch.render.PageRenderer
import com.pagepatch.ui.res.Res
import com.pagepatch.ui.res.error_page_count
import com.pagepatch.ui.res.error_unreadable
import com.pagepatch.ui.res.view_only_page_count
import com.pagepatch.ui.res.view_only_unreadable
import org.jetbrains.compose.resources.StringResource
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * An open document: core's parsed file for text, links and image areas, and a renderer for pixels. Core's
 * objects are not thread-safe, so everything that reads `doc` runs on one thread, the viewer's core dispatcher.
 * `viewOnly`: core couldn't read the file, only the renderer could; `doc` is blank pages of the rendered sizes, and
 * the string resource says why find, selection, links and editing are off.
 */
class ViewerDocument(
    val name: String,
    val doc: PdfDocument,
    val renderer: PageRenderer,
    private val privateCopy: File?,
    val viewOnly: StringResource? = null,
) : Closeable {
    val pageCount: Int = doc.pages().size
    /** Size of the file as opened (decrypted, when it was encrypted). */
    val fileSize: Long? = privateCopy?.length()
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
    class Damaged(val reason: UiText) : OpenResult
    /** The file crashed the renderer last time (see [RenderGuard]); [key] names it there. */
    class CrashedBefore(val key: String) : OpenResult
}

/**
 * Keeps a file that crashed the renderer in native code from crashing it again (Android's PdfGuard). A file is
 * known by the [key] of the bytes it renders.
 */
interface RenderGuard {
    fun key(bytes: ByteArray): String
    fun isCrashed(key: String): Boolean
    fun <T> guard(key: String, block: () -> T): T
    /** "Try again": the file is rendered again. Disk I/O: off the main thread. */
    fun forget(key: String)
}

/** Each call of [inner] runs inside the guard for the file [key] names. */
private class GuardedRenderer(private val inner: PageRenderer, private val guard: RenderGuard, private val key: String) : PageRenderer {
    override val pageCount: Int get() = inner.pageCount
    override fun pageSize(pageIndex: Int) = guard.guard(key) { inner.pageSize(pageIndex) }
    override fun render(pageIndex: Int, width: Int, height: Int): ImageBitmap = guard.guard(key) { inner.render(pageIndex, width, height) }
    override fun renderRegion(pageIndex: Int, pageWidth: Int, pageHeight: Int, left: Int, top: Int, width: Int, height: Int): ImageBitmap =
        guard.guard(key) { inner.renderRegion(pageIndex, pageWidth, pageHeight, left, top, width, height) }
    override fun close() = guard.guard(key) { inner.close() }
}

/**
 * Opens a PDF from its bytes. The renderer gets a private copy of the file, decrypted when the source is
 * encrypted, so it never needs the password and never reads the source again.
 */
class DocumentOpener(
    private val copyDir: File,
    private val rendererFactory: (File) -> PageRenderer,
    private val guard: RenderGuard,
) {
    /** Takes a file that crashed the renderer off the guard's list (see [RenderGuard.forget]). */
    fun forget(key: String) = guard.forget(key)

    /** `viewOnly`: a file core can't read, or whose pages it counts otherwise, opens as the renderer shows it. */
    fun open(name: String, bytes: ByteArray, password: String?, viewOnly: Boolean = false): OpenResult {
        val loaded = try {
            loadPdf(bytes, password)
        } catch (e: PdfError) {
            return when (e.code) {
                PdfError.Code.ENCRYPTED -> OpenResult.NeedsPassword
                PdfError.Code.BAD_PASSWORD -> OpenResult.WrongPassword
                else -> OpenResult.Damaged(UiText.raw(e.message ?: e.code.name)).let { if (viewOnly) rendered(name, bytes, Res.string.view_only_unreadable, it) else it }
            }
        }
        copyDir.mkdirs()
        val copy = File.createTempFile("open-", ".pdf", copyDir)
        var opened: PageRenderer? = null
        try {
            val rendered = if (loaded.decrypted) loaded.doc.saveClassic() else bytes
            val key = guard.key(rendered)
            if (guard.isCrashed(key)) {
                copy.delete()
                return OpenResult.CrashedBefore(key)
            }
            copy.writeBytes(rendered)
            val renderer = GuardedRenderer(guard.guard(key) { rendererFactory(copy) }, guard, key).also { opened = it }
            if (renderer.pageCount != loaded.doc.pages().size) {
                // The renderer's pages are the ones shown; the parser's don't match them, so nothing of it is used.
                if (viewOnly) return OpenResult.Opened(ViewerDocument(name, blankPages(renderer), renderer, copy, Res.string.view_only_page_count))
                renderer.close()
                copy.delete()
                return OpenResult.Damaged(UiText.res(Res.string.error_page_count, renderer.pageCount, loaded.doc.pages().size))
            }
            return OpenResult.Opened(ViewerDocument(name, loaded.doc, renderer, copy))
        } catch (e: IOException) {
            copy.delete()
            return OpenResult.Damaged(UiText.of(e.message, Res.string.error_unreadable))
        } catch (e: SecurityException) {
            // PdfRenderer's answer to a file it takes for encrypted.
            copy.delete()
            return OpenResult.Damaged(UiText.of(e.message, Res.string.error_unreadable))
        } catch (e: RuntimeException) {
            // Core reads objects as they're needed: a page tree, outline or object broken past the header ends here.
            if (e is kotlinx.coroutines.CancellationException) throw e
            opened?.close()
            copy.delete()
            return OpenResult.Damaged(UiText.raw(e.message ?: e.toString()))
        }
    }

    /** The file as the renderer alone shows it, view only; `failed` when the renderer can't open it either. */
    private fun rendered(name: String, bytes: ByteArray, why: StringResource, failed: OpenResult.Damaged): OpenResult {
        val key = guard.key(bytes)
        if (guard.isCrashed(key)) return OpenResult.CrashedBefore(key)
        copyDir.mkdirs()
        val copy = File.createTempFile("open-", ".pdf", copyDir)
        try {
            copy.writeBytes(bytes)
            val renderer = GuardedRenderer(guard.guard(key) { rendererFactory(copy) }, guard, key)
            if (renderer.pageCount == 0) {
                renderer.close()
                copy.delete()
                return failed
            }
            return OpenResult.Opened(ViewerDocument(name, blankPages(renderer), renderer, copy, why))
        } catch (e: IOException) {
            copy.delete()
            return failed
        } catch (e: SecurityException) {
            copy.delete()
            return failed
        }
    }

    private fun blankPages(renderer: PageRenderer) = com.pagepatch.core.blankPages((0 until renderer.pageCount).map { renderer.pageSize(it) })
}
