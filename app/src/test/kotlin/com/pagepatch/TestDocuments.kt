package com.pagepatch

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.Color
import com.pagepatch.document.DocumentOpener
import com.pagepatch.document.OpenResult
import com.pagepatch.document.ViewerDocument
import com.pagepatch.render.PageRenderer
import com.pagepatch.document.UriAccess
import com.pagepatch.document.Workspaces
import com.pagepatch.fonts.AppFonts
import com.pagepatch.recent.RecentFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

/** The fixtures written by scripts/export-goldens.sh. */
object Fixtures {
    val root = File(System.getProperty("pagepatch.root") ?: error("pagepatch.root is not set"))

    fun bytes(name: String): ByteArray = File(root, "fixtures/$name.pdf").readBytes()
}

/**
 * Stands in for PdfRenderer and counts what was rendered. Pages are white with grey bars every 24 px, a stand-in
 * for lines of text, so screenshots show where pages are and what night reading inverts.
 */
class FakeRenderer(override val pageCount: Int, private val bars: Boolean = true, private val fail: Map<Int, Throwable> = emptyMap()) : PageRenderer {
    val rendered = ArrayList<Int>()
    /** Parts rendered with renderRegion: page, full width and height, left, top, width, height. */
    val regions = ArrayList<List<Int>>()
    var closed = false

    override fun pageSize(pageIndex: Int) = 612.0 to 792.0

    override fun render(pageIndex: Int, width: Int, height: Int): ImageBitmap {
        check(!closed) { "render after close" }
        rendered.add(pageIndex)
        fail[pageIndex]?.let { throw it }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val bar = IntArray(width * 6) { Color.GRAY }
        if (bars) for (y in 24 until height - 6 step 24) bitmap.setPixels(bar, 0, width, 0, y, width, 6)
        return bitmap.asImageBitmap()
    }

    override fun renderRegion(pageIndex: Int, pageWidth: Int, pageHeight: Int, left: Int, top: Int, width: Int, height: Int): ImageBitmap {
        check(!closed) { "render after close" }
        regions.add(listOf(pageIndex, pageWidth, pageHeight, left, top, width, height))
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }.asImageBitmap()
    }

    override fun close() {
        closed = true
    }
}

/** A DocumentOpener whose renderer is a FakeRenderer; `renderers` keeps each one it made. `bars`: see FakeRenderer. */
/** `fail`: pages whose render throws, as PdfRenderer does on a page it can't read or one too large for memory. */
/** `rendererPages`: the renderer reads this many pages whatever the parser says, as PdfRenderer can on a damaged file. */
class FakeOpener(bars: Boolean = true, fail: Map<Int, Throwable> = emptyMap(), rendererPages: Int? = null) {
    val renderers = ArrayList<FakeRenderer>()
    private val dir: File = Files.createTempDirectory("pagepatch-test").toFile()
    val opener = DocumentOpener(dir, { file ->
        // The fake counts pages the way the real renderer would, from the private copy.
        val pages = rendererPages ?: try {
            com.pagepatch.core.loadPdf(file.readBytes()).doc.pages().size
        } catch (e: com.pagepatch.core.PdfError) {
            throw IOException("file not in PDF format")
        }
        FakeRenderer(pages, bars, fail).also { renderers.add(it) }
    }, com.pagepatch.crash.PdfGuard)

    fun open(name: String, password: String? = null): ViewerDocument =
        (opener.open(name, Fixtures.bytes(name), password) as OpenResult.Opened).document
}

/**
 * Files behind test URIs: content://test/<fixture> reads a fixture (encrypted/cyrillic-subset has the user
 * password "secret"), content://test/broken holds no PDF and content://test/gone cannot be read. A write
 * replaces what the URI reads; `failAfter` makes the next write break after that many bytes, as a provider
 * that throws half-way, leaving the file cut short.
 */
class FakeFiles : UriAccess {
    val content = HashMap<String, ByteArray>()
    var failAfter: Int? = null
    var writes = 0

    override fun size(uri: String): Long = read(uri).size.toLong()

    override fun openInput(uri: String): InputStream = ByteArrayInputStream(read(uri))

    private fun read(uri: String): ByteArray = content[uri] ?: when (val name = uri.removePrefix("content://test/")) {
        "broken" -> "hello, not a PDF".toByteArray()
        "gone" -> throw IOException("No such file")
        else -> Fixtures.bytes(name)
    }

    override fun openOutput(uri: String): OutputStream {
        writes++
        val limit = failAfter.also { failAfter = null }
        content[uri] = ByteArray(0)
        return object : OutputStream() {
            val buf = ByteArrayOutputStream()
            override fun write(b: Int) {
                if (limit != null && buf.size() >= limit) throw IOException("The provider stopped after $limit bytes")
                buf.write(b)
                content[uri] = buf.toByteArray()
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                for (i in off until off + len) write(b[i].toInt())
            }
        }
    }
}

/** An AppState on the test thread, with fake files and renderers and real workspaces in a temporary folder. */
fun testApp(
    opener: FakeOpener,
    files: FakeFiles,
    recent: RecentFiles,
    workspaces: Workspaces = Workspaces(Files.createTempDirectory("workspaces").toFile()),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
    requestSaveAs: (String) -> Unit = {},
    clock: () -> Long = System::currentTimeMillis,
    io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined,
    requestExport: (String, Boolean) -> Unit = { _, _ -> },
    requestPrint: (String, android.print.PrintDocumentAdapter) -> Unit = { _, _ -> },
    signatureStore: com.pagepatch.editor.SignatureStore? = null,
    requestSignatureImage: () -> Unit = {},
    imageDecoder: com.pagepatch.core.edit.ImageDecoder? = null,
    requestFontFile: () -> Unit = {},
    share: (File, String) -> Unit = { _, _ -> },
    shareDir: File? = null,
    requestSavePage: ((String) -> Unit)? = null,
    leave: () -> Unit = {},
    fonts: AppFonts = AppFonts(RuntimeEnvironment.getApplication().assets, Files.createTempDirectory("user-fonts").toFile(), File(Files.createTempDirectory("font-index").toFile(), "index.json"), 1) { emptyList() },
) = AppState(
    recent, opener.opener, files, workspaces, fonts,
    scope, io, Dispatchers.Unconfined, Dispatchers.Unconfined,
    requestSaveAs = requestSaveAs, requestExport = requestExport, clock = clock,
    requestPrint = { name, job -> requestPrint(name, com.pagepatch.print.PdfPrintAdapter(job.name, job.bytes, job.pageCount, scope, Dispatchers.Unconfined, io)) },
    signatureStore = signatureStore, requestSignatureImage = requestSignatureImage, imageDecoder = imageDecoder,
    requestFontFile = requestFontFile, addFont = fonts::add, share = share, shareDir = shareDir,
    requestSavePage = requestSavePage, leave = leave,
)

/** The app with FakeRenderer in place of PdfRenderer, which Robolectric doesn't have; every test runs with it (robolectric.properties). */
class TestApp : PagepatchApp() {
    override val catchCrashes = false

    override fun renderer(file: File): PageRenderer = FakeRenderer(com.pagepatch.core.loadPdf(file.readBytes()).doc.pages().size)
}

/** Runs the main looper until `done`, while the activity's background threads work; fails after 20 s. */
fun waitUntil(what: String, done: () -> Boolean) {
    val end = System.currentTimeMillis() + 20_000
    while (!done()) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        if (System.currentTimeMillis() > end) throw AssertionError("Timed out waiting for $what")
        Thread.sleep(5)
    }
}
