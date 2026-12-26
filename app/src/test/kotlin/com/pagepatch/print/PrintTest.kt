package com.pagepatch.print

import android.content.Context
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.LayoutRecorder
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.WriteRecorder
import com.pagepatch.AppState
import com.pagepatch.FakeFiles
import com.pagepatch.FakeOpener
import com.pagepatch.Fixtures
import com.pagepatch.Screen
import com.pagepatch.Source
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.recent.RecentFiles
import com.pagepatch.testApp
import com.pagepatch.waitUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.nio.file.Files

/** The M10 gate: the print adapter's page count and page ranges, and printing an edited file writes what Save writes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PrintTest {
    private val unconfined = Dispatchers.Unconfined

    private fun adapter(name: String, bytes: ByteArray) =
        PdfPrintAdapter(name, bytes, loadPdf(bytes).doc.pageCount(), CoroutineScope(unconfined), unconfined, unconfined)

    private fun layout(a: PrintDocumentAdapter): Int {
        val r = LayoutRecorder()
        a.onLayout(null, PrintAttributes.Builder().build(), CancellationSignal(), r, null)
        return r.info!!.pageCount
    }

    /** What the adapter writes for `ranges`, and the ranges it reports. */
    private fun write(a: PrintDocumentAdapter, vararg ranges: PageRange): Pair<ByteArray, List<String>> {
        val out = Files.createTempFile("print", ".pdf").toFile()
        val r = WriteRecorder()
        ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE).use { fd ->
            a.onWrite(arrayOf(*ranges), fd, CancellationSignal(), r)
            waitUntil("the write") { r.pages != null || r.failure != null }
        }
        assertNull(r.failure)
        return out.readBytes() to r.pages!!.map { "${it.start}-${it.end}" }
    }

    private fun models(bytes: ByteArray) = analyzeDocument(loadPdf(bytes).doc).map { it.model.toJson().stringify() }

    /** A golden page's model as page `to` of another file: its index and the ids made from it. */
    private fun renumbered(page: Json, from: Int, to: Int): String = page.stringify()
        .replace("\"pageIndex\":$from,", "\"pageIndex\":$to,")
        .replace(Regex("\"(b-|r-)?p$from-page$from-"), "\"$1p$to-page$to-")
        .replace("\"t-p$from-", "\"t-p$to-")
        .replace("\"streamId\":\"page:$from\"", "\"streamId\":\"page:$to\"")

    @Test fun theLayoutHasThePageCountAndPages2To4PrintAsThemselves() {
        val golden = Json.parse(File(Fixtures.root, "golden/models/merged-300.json").readText()).obj
        val a = adapter("merged-300.pdf", Fixtures.bytes("merged-300"))
        assertEquals(golden.getValue("pageCount").num.toInt(), layout(a))

        val (bytes, reported) = write(a, PageRange(1, 3))
        assertEquals(listOf("1-3"), reported)
        val pages = golden.getValue("pages").arr
        assertEquals((1..3).map { renumbered(pages[it], it, it - 1) }, models(bytes))
    }

    @Test fun allPagesPrintTheBytesAsTheyAre() {
        val bytes = Fixtures.bytes("labelled")
        val (out, reported) = write(adapter("labelled.pdf", bytes), PageRange.ALL_PAGES)
        assertArrayEquals(bytes, out)
        assertEquals(listOf("${PageRange.ALL_PAGES.start}-${PageRange.ALL_PAGES.end}"), reported)
    }

    @Test fun printingAnEditedFileWritesWhatSaveWrites() {
        val uri = "content://test/labelled"
        val files = FakeFiles().apply { writable.add(uri) }
        var printed: PrintDocumentAdapter? = null
        val recent = RecentFiles(RuntimeEnvironment.getApplication().getSharedPreferences("recent-print", Context.MODE_PRIVATE), { setOf(uri) })
        val app: AppState = testApp(FakeOpener(), files, recent, requestPrint = { _, a -> printed = a })
        app.open(Source(uri, "labelled.pdf", writable = true))
        waitUntil("the viewer") { app.screen is Screen.Viewer }
        val box = analyzeDocument(loadPdf(Fixtures.bytes("labelled")).doc)[2].model.textBoxes[0]
        app.edit(Json.parse("""{"type":"replaceText","elementId":"${box.id}","text":"Printed"}"""))
        waitUntil("the edit") { app.ops.size == 1 && !app.busy }
        // The golden arrangement: page 4, page 1 turned, page 3; page 2 goes.
        app.edit(Json.parse(File(Fixtures.root, "golden/edits/arrange-pages.json").readText()).obj.getValue("ops").arr.last())
        waitUntil("the arrangement") { app.ops.size == 2 && !app.busy }

        app.print()
        waitUntil("the print dialog") { printed != null }
        assertEquals(3, layout(printed!!))
        val (out, _) = write(printed!!, PageRange.ALL_PAGES)
        app.save()
        waitUntil("the save") { !app.unsaved }
        assertArrayEquals(files.content.getValue(uri), out)
        // A range of the arranged file: its second page is the original page 1, turned.
        val (second, _) = write(printed!!, PageRange(1, 1))
        assertEquals(listOf(models(out)[1].let { Json.parse(it) }.let { renumbered(it, 1, 0) }), models(second))
    }
}
