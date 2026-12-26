package com.pagepatch

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.document.Mode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The intent table of the brief: each entry starts the activity in its mode with its files, in order. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = TestApp::class)
class IntentTest {
    private val context = RuntimeEnvironment.getApplication()

    private val started = ArrayList<org.robolectric.android.controller.ActivityController<MainActivity>>()

    /** Each test's activity goes before the next test starts, so no render work of one runs into the next. */
    @org.junit.After fun destroyActivities() {
        started.forEach { it.pause().stop().destroy() }
    }

    /** content://test.files/<path>, serving a fixture's bytes. */
    private fun uri(path: String, fixture: String = "labelled"): Uri {
        val u = Uri.parse("content://test.files/$path")
        shadowOf(context.contentResolver).registerInputStreamSupplier(u) { Fixtures.bytes(fixture).inputStream() }
        return u
    }

    private fun start(intent: Intent): MainActivity {
        intent.component = ComponentName(context, MainActivity::class.java)
        return Robolectric.buildActivity(MainActivity::class.java, intent).setup().also { started.add(it) }.get()
    }

    private fun viewerOf(a: MainActivity): Screen.Viewer {
        waitUntil("the viewer") { a.app.screen is Screen.Viewer || a.app.screen is Screen.Damaged }
        return a.app.screen as Screen.Viewer
    }

    /** The manifest's filters take the intent, as the system would resolve it. */
    private fun resolves(intent: Intent): Boolean =
        context.packageManager.queryIntentActivities(intent, 0).any { it.activityInfo.name == MainActivity::class.java.name }

    @Test fun viewOpensTheViewer() {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri("docs/labelled.pdf"), "application/pdf")
        assertTrue(resolves(i))
        val v = viewerOf(start(i))
        assertEquals(Mode.VIEW, v.mode)
        assertEquals("content://test.files/docs/labelled.pdf", v.uri)
        assertEquals("labelled.pdf", v.state.document.name)
    }

    @Test fun sendOpensEditModeOnPage1() {
        val i = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri("shared/report.pdf", "merged-300"))
        assertTrue(resolves(i))
        val v = viewerOf(start(i))
        assertEquals(Mode.EDIT, v.mode)
        assertEquals("content://test.files/shared/report.pdf", v.uri)
        assertEquals(0, v.state.position)
    }

    @Test fun editOpensEditMode() {
        val i = Intent(Intent.ACTION_EDIT).setDataAndType(uri("docs/links.pdf", "links"), "application/pdf")
        assertTrue(resolves(i))
        assertEquals(Mode.EDIT, viewerOf(start(i)).mode)
    }

    @Test fun anOctetStreamWithAPdfPathOpensAndOneWithoutStaysOnTheLauncher() {
        val pdf = Intent(Intent.ACTION_VIEW).setDataAndType(uri("download/file.pdf"), "application/octet-stream")
        assertTrue(resolves(pdf))
        assertEquals(Mode.VIEW, viewerOf(start(pdf)).mode)
        val untyped = Intent(Intent.ACTION_VIEW, uri("download/untyped.PDF"))
        assertTrue(resolves(untyped))
        assertEquals(Mode.VIEW, viewerOf(start(untyped)).mode)

        // The filters are not a catch-all: an image or a .bin file is not offered to the app.
        assertFalse(resolves(Intent(Intent.ACTION_VIEW).setDataAndType(uri("photos/cat.jpg"), "image/jpeg")))
        val other = Intent(Intent.ACTION_VIEW).setDataAndType(uri("download/file.bin"), "application/octet-stream")
        assertFalse(resolves(other))
        val a = start(other)
        waitUntil("the launcher") { a.app.screen is Screen.Launcher }
        assertEquals(Screen.Launcher, a.app.screen)
    }

    @Test fun sendMultipleOpensMergeWithThePdfsInTheOrderReceived() {
        val image = Uri.parse("content://test.files/photos/cat.jpg")
        shadowOf(context.contentResolver).registerInputStreamSupplier(image) { ByteArray(10).inputStream() }
        val uris = arrayListOf(uri("in/c.pdf", "links"), uri("in/a.pdf", "labelled"), image, uri("in/b.pdf", "table"))
        val i = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        assertTrue(resolves(i))
        val a = start(i)
        waitUntil("Merge & Pages") { a.app.screen is Screen.Merge }
        val m = a.app.screen as Screen.Merge
        assertEquals(listOf("c.pdf", "a.pdf", "b.pdf"), m.files.map { it.name })
        assertEquals(1, m.skipped)
        // Each file was copied into app storage, so the merge no longer needs the senders' grants.
        assertEquals(listOf("links", "labelled", "table").map { Fixtures.bytes(it).toList() }, m.files.map { it.copy.readBytes().toList() })
    }

    /** The M7 gate: three fixtures sent together, merged as the golden merge cuts them, give its page models. */
    @Test fun sendMultipleWithThreeFixturesMergesToTheGoldenMerge() {
        val uris = arrayListOf(uri("in/latin.pdf", "latin-standard14"), uri("in/table.pdf", "table"), uri("in/labelled.pdf", "labelled"))
        val a = start(Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/pdf").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris))
        waitUntil("the three files read") { (a.app.screen as? Screen.Merge)?.state?.let { !it.busy && it.sources.size == 3 } == true }
        val m = (a.app.screen as Screen.Merge).state
        // golden/merges/merge-three.json takes pages 2-3 of labelled.pdf.
        m.remove(m.pages.filter { it.file == 2 && it.pageIndex !in 1..2 }.map { it.key })
        val bytes = kotlinx.coroutines.runBlocking { m.bytesOf(com.pagepatch.merge.MergeExport.All("merged.pdf")) }
        val golden = Json.parse(java.io.File(Fixtures.root, "golden/merges/merge-three.json").readText())
        val pages = analyzeDocument(loadPdf(bytes).doc).map { it.model.toJson() }
        assertEquals(golden.obj.getValue("pageCount").num.toInt(), pages.size)
        assertEquals(golden.obj.getValue("pages").stringify(), Json.Arr(pages).stringify())
    }

    /** Ctrl+V and a drop both go through the clipboard data: one PDF opens, several open Merge & Pages, which takes more. */
    @Test fun pastedPdfsOpenAndSeveralGoToMerge() {
        val a = start(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("text", "not a file"))
        assertFalse(a.paste())
        assertEquals(Screen.Launcher, a.app.screen)

        clipboard.setPrimaryClip(android.content.ClipData.newRawUri("PDF", uri("copied/labelled.pdf")))
        assertTrue(a.paste())
        assertEquals("content://test.files/copied/labelled.pdf", viewerOf(a).uri)
        assertEquals(Mode.VIEW, viewerOf(a).mode)

        val two = android.content.ClipData.newRawUri("PDFs", uri("copied/a.pdf", "table"))
        two.addItem(android.content.ClipData.Item(uri("copied/b.pdf", "links")))
        clipboard.setPrimaryClip(two)
        assertTrue(a.paste())
        waitUntil("Merge & Pages") { (a.app.screen as? Screen.Merge)?.state?.let { !it.busy && it.sources.size == 2 } == true }
        assertEquals(listOf("a.pdf", "b.pdf"), (a.app.screen as Screen.Merge).files.map { it.name })

        clipboard.setPrimaryClip(android.content.ClipData.newRawUri("PDF", uri("copied/c.pdf", "latin-standard14")))
        assertTrue(a.paste())
        // A copy after the merge opened used to stop at once: it checked the finished opening job.
        waitUntil("the added file") { (a.app.screen as? Screen.Merge)?.state?.let { !it.busy && it.sources.size == 3 } == true }
    }

    @Test fun theIconShortcutsOpenThePickersAndListTheLastFiles() {
        val open = start(Intent(com.pagepatch.document.ACTION_OPEN_FILE))
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(open).nextStartedActivityForResult.intent.action)
        val merge = start(Intent(com.pagepatch.document.ACTION_MERGE))
        val picked = shadowOf(merge).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picked.action)
        assertTrue("several files", picked.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))

        val shortcuts = context.getSystemService(android.content.pm.ShortcutManager::class.java)
        val file = uri("docs/labelled.pdf")
        context.contentResolver.takePersistableUriPermission(file, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        viewerOf(start(Intent(Intent.ACTION_VIEW).setDataAndType(file, "application/pdf")))
        waitUntil("the file's shortcut") { shortcuts.dynamicShortcuts.any { it.intent?.data == file } }
        assertEquals("labelled.pdf", shortcuts.dynamicShortcuts.first { it.intent?.data == file }.shortLabel)
    }

    @Test fun theLauncherIntentShowsTheLauncher() {
        val a = start(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER))
        assertEquals(Screen.Launcher, a.app.screen)
    }
}
