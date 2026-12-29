package com.pagepatch

import com.pagepatch.ui.res.*
import android.content.Context
import android.graphics.BitmapFactory
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import com.pagepatch.core.pdf.PdfDocument
import com.pagepatch.core.viewer.DocumentText
import com.pagepatch.document.Mode
import com.pagepatch.document.Workspaces
import com.pagepatch.recent.RecentFiles
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import org.robolectric.annotation.GraphicsMode
import java.nio.file.Files

/** The launcher and opening files, with recent files in real SharedPreferences and a fake renderer. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppStateTest {
    private val files = FakeOpener()
    private val granted = HashSet<String>()
    private val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("recent-test", Context.MODE_PRIVATE)
    private var now = 1_000L

    private fun app() = testApp(files, FakeFiles(), RecentFiles(prefs, { granted.toSet() }), clock = { now++ })

    private fun AppState.openFixture(name: String) {
        granted.add("content://test/$name")
        open(Source("content://test/$name", "$name.pdf"))
    }

    private val AppState.viewer get() = (screen as Screen.Viewer).state

    @Test
    fun theLauncherStartsEmpty() {
        val app = app()
        assertEquals(Screen.Launcher, app.screen)
        assertTrue(app.recentFiles.isEmpty())
    }

    @Test
    fun openedFilesAreListedNewestFirst() {
        val app = app()
        app.openFixture("labelled")
        app.closeViewer()
        app.openFixture("links")
        app.closeViewer()
        assertEquals(listOf("links.pdf", "labelled.pdf"), app.recentFiles.map { it.name })
        assertTrue(app.recentFiles.all { it.available })
    }

    @Test
    fun backFromAFileAnotherAppSentGoesBackToThatApp() {
        var left = 0
        val app = testApp(files, FakeFiles(), RecentFiles(prefs, { granted.toSet() }), clock = { now++ }, leave = { left++ })
        app.returnToSender = true
        app.openFixture("labelled")
        app.closeViewer()
        assertEquals(1, left)
        assertFalse(app.returnToSender)
        app.openFixture("links")
        app.closeViewer()
        assertEquals(1, left)
        assertEquals(Screen.Launcher, app.screen)
    }

    @Test
    fun bookmarksAreKeptForTheFileAndComeBackWhenItReopens() {
        val app = app()
        app.openFixture("labelled")
        app.viewer.setViewport(1080.0, 2400.0)
        app.viewer.toggleBookmark(2)
        app.viewer.toggleBookmark(0)
        assertEquals(listOf(0, 2), app.viewer.bookmarks)
        app.closeViewer()
        assertEquals(listOf(0, 2), app.recentFiles.single().bookmarks)
        app.openFixture("labelled")
        assertEquals(listOf(0, 2), app.viewer.bookmarks)
        app.viewer.toggleBookmark(0)
        assertEquals(listOf(2), app.viewer.bookmarks)
        app.closeViewer()
        app.openFixture("links")
        assertTrue("another file has its own", app.viewer.bookmarks.isEmpty())
    }

    @Test
    fun thePageOnScreenIsSharedAsAPng() {
        val shared = ArrayList<java.io.File>()
        val app = testApp(files, FakeFiles(), RecentFiles(prefs, { granted.toSet() }), share = { f, _ -> shared.add(f) },
            shareDir = java.nio.file.Files.createTempDirectory("share").toFile())
        app.openFixture("labelled")
        app.viewer.setViewport(1080.0, 2400.0)
        app.viewer.goToPage(2)
        app.sharePage()
        val file = shared.single()
        assertEquals("labelled-p3.png", file.name)
        assertEquals(2, files.renderers.last().rendered.last())
        val png = android.graphics.BitmapFactory.decodeFile(file.path)
        val g = app.viewer.document.geometry[2]
        val scale = 2048 / maxOf(g.width, g.height)
        assertEquals("the longer side is 2048 px", 2048, maxOf(png.width, png.height))
        assertEquals(Math.round(g.width * scale).toInt(), png.width)
        assertFalse(app.writing)
    }

    @Test
    fun thePageOnScreenIsSavedAsAPngWhereTheUserPicks() {
        val asked = ArrayList<String>()
        val written = FakeFiles()
        val app = testApp(files, written, RecentFiles(prefs, { granted.toSet() }), requestSavePage = { asked.add(it) })
        app.openFixture("labelled")
        app.viewer.setViewport(1080.0, 2400.0)
        app.viewer.goToPage(2)
        app.savePage()
        assertEquals(listOf("labelled-p3.png"), asked)
        assertTrue("busy until the dialog answers", app.writing)
        app.savePageTo(null, null)
        assertFalse(app.writing)
        assertTrue(written.content.isEmpty())

        app.savePage()
        app.savePageTo("content://test/page.png", "page.png")
        val png = android.graphics.BitmapFactory.decodeByteArray(written.content.getValue("content://test/page.png"), 0, written.content.getValue("content://test/page.png").size)
        assertEquals("the longer side is 2048 px", 2048, maxOf(png.width, png.height))
        assertEquals("page.png", app.savedName)
        assertFalse(app.writing)
    }

    @Test
    fun anEntryWhoseGrantLapsedIsMarkedAndCanBeRemoved() {
        val app = app()
        app.openFixture("labelled")
        app.closeViewer()
        granted.clear()
        app.refreshRecent()
        val entry = app.recentFiles.single()
        assertFalse(entry.available)
        app.removeRecent(entry)
        assertTrue(app.recentFiles.isEmpty())
    }

    @Test
    fun reopeningAFileReturnsToItsLastPageAndZoom() {
        val app = app()
        app.openFixture("merged-300")
        app.viewer.setViewport(1080.0, 2400.0)
        app.viewer.goToPage(40)
        app.viewer.setZoom(1.5)
        val page = app.viewer.currentPage
        app.closeViewer()
        assertEquals(page, app.recentFiles.single().lastPage)
        app.openFixture("merged-300")
        app.viewer.setViewport(1080.0, 2400.0)
        assertEquals(page, app.viewer.currentPage)
        assertEquals(1.5, app.viewer.zoom, 0.0)
    }

    @Test
    fun aFileThatCrashedTheRendererIsntShownAgainUntilTryAgain() {
        val dir = java.nio.file.Files.createTempDirectory("guard").toFile()
        com.pagepatch.crash.PdfGuard.init(dir, lastExitNativeCrash = true)
        try {
            // The renderer died on this file: its marker is still there at the next start.
            val key = com.pagepatch.crash.PdfGuard.key(Fixtures.bytes("cyrillic-subset"))
            File(dir, "pdf_guard").mkdirs()
            File(dir, "pdf_guard/1-1.open").writeText(key)
            com.pagepatch.crash.PdfGuard.init(dir, lastExitNativeCrash = true)
            val app = app()
            val renderers = files.renderers.size
            app.openFixture("cyrillic-subset")
            val s = app.screen as Screen.Damaged
            assertEquals(key, s.crashedKey)
            assertEquals("no renderer opened the file", renderers, files.renderers.size)
            app.retryCrashed(key)
            assertTrue(app.screen is Screen.Viewer)
            assertFalse(com.pagepatch.crash.PdfGuard.isCrashed(key))
        } finally {
            com.pagepatch.crash.PdfGuard.init(File(dir, "unused"), lastExitNativeCrash = false)
            dir.deleteRecursively()
        }
    }

    @Test
    fun aFileOnlyTheRendererReadsOpensViewOnlyAndSaysWhy() {
        var printed = 0
        val app = testApp(FakeOpener(rendererPages = 2), FakeFiles(), RecentFiles(prefs, { granted.toSet() }), requestPrint = { _, _ -> printed++ })
        app.open(Source("content://test/broken", "broken.pdf", Mode.EDIT))
        val s = app.screen as Screen.Viewer
        assertEquals("an edit request is shown for viewing", Mode.VIEW, s.mode)
        assertEquals(2, s.state.pageCount)
        assertTrue(s.state.viewOnly)
        assertEquals(Res.string.view_only_unreadable, s.state.message)
        s.state.openFind()
        assertFalse(s.state.findOpen)
        app.print()
        assertEquals(0, printed)

        // The parser reads the file, but the renderer finds other pages: its pages are shown, view only.
        val mismatch = testApp(FakeOpener(rendererPages = 9), FakeFiles(), RecentFiles(prefs, { granted.toSet() }))
        mismatch.open(Source("content://test/labelled", "labelled.pdf"))
        val m = mismatch.screen as Screen.Viewer
        assertEquals(9, m.state.pageCount)
        assertEquals(Res.string.view_only_page_count, m.state.message)
    }

    @Test
    fun aFileBrokenPastItsHeaderShowsAsDamagedInsteadOfClosingTheApp() {
        // It parses, but its page tree is a number: reading the pages throws, which used to reach the crash handler.
        val broken = "%PDF-1.4\n1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n2 0 obj\n42\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF\n"
        val content = FakeFiles().apply { this.content["content://test/no-pages"] = broken.toByteArray() }
        val app = testApp(files, content, RecentFiles(prefs, { granted.toSet() }))
        app.open(Source("content://test/no-pages", "no-pages.pdf"))
        assertEquals("no-pages.pdf", (app.screen as Screen.Damaged).name)
    }

    @Test
    fun workspaceReadsAndDeletesWaitForTheIoThread() {
        val queued = ArrayDeque<Runnable>()
        val io = java.util.concurrent.Executor { queued.add(it) }.asCoroutineDispatcher()
        fun drain() { while (queued.isNotEmpty()) queued.removeFirst().run() }
        val workspaces = Workspaces(java.nio.file.Files.createTempDirectory("workspaces").toFile())
        val app = testApp(files, FakeFiles(), RecentFiles(prefs, { granted.toSet() }), workspaces, io = io)
        app.openFixture("labelled")
        drain()
        val id = app.workspaceId!!
        assertTrue(workspaces.exists(id))
        app.closeViewer()
        assertTrue("not deleted on the calling thread", workspaces.exists(id))
        drain()
        assertFalse(workspaces.exists(id))

        val kept = workspaces.newId()
        workspaces.write(com.pagepatch.document.WorkspaceState(kept, "content://test/labelled", "labelled.pdf", false, Mode.VIEW, emptyList(), 0, 0, 1.0, now))
        workspaces.copyOf(kept).writeBytes(Fixtures.bytes("labelled"))
        app.restore(kept)
        assertTrue("not read on the calling thread", app.screen is Screen.Opening)
        drain()
        assertTrue(app.screen is Screen.Viewer)
    }

    @Test
    fun aDamagedFileShowsAClearMessage() {
        val app = app()
        app.open(Source("content://test/broken", "broken.pdf"))
        val s = app.screen as Screen.Damaged
        assertEquals("broken.pdf", s.name)
        val reason = s.reason.let { t -> kotlinx.coroutines.runBlocking { t.load() } }
        assertTrue(reason, reason.contains("Not a PDF"))
        app.closeViewer()
        assertEquals(Screen.Launcher, app.screen)
        app.open(Source("content://test/gone", "gone.pdf"))
        assertEquals("No such file", (app.screen as Screen.Damaged).reason.let { t -> kotlinx.coroutines.runBlocking { t.load() } })
        assertTrue("a file that failed to open is not listed", app.recentFiles.isEmpty())
    }

    @Test
    fun anEncryptedFileAsksForItsPasswordUntilItIsRight() {
        val app = app()
        app.openFixture("encrypted/cyrillic-subset")
        val ask = app.screen as Screen.Password
        assertFalse(ask.wrong)
        app.submitPassword("nope")
        assertTrue((app.screen as Screen.Password).wrong)
        app.submitPassword("secret")
        val v = app.viewer
        assertEquals(1, v.pageCount)
        // The renderer got the decrypted copy, so it opened without the password.
        assertEquals(1, files.renderers.single().pageCount)
        assertTrue(v.document.text.page(0).text.contains("редактора"))
        app.closeViewer()
        assertEquals(Screen.Launcher, app.screen)
    }

    @Test
    fun aProtectedFileIsEditedAndSavedWithoutItsPasswordAfterAWarning() {
        val fake = FakeFiles()
        val workspaces = Workspaces(Files.createTempDirectory("ws").toFile())
        var askedFor: String? = null
        val app = testApp(files, fake, RecentFiles(prefs, { granted.toSet() }), workspaces, requestSaveAs = { askedFor = it })
        app.open(Source("content://test/encrypted/cyrillic-subset", "secret.pdf"))
        app.submitPassword("secret")
        val box = analyzeDocument(app.viewer.document.doc)[0].model.textBoxes[0]
        app.edit(Json.parse("""{"type":"replaceText","elementId":"${box.id}","text":"Новый текст"}"""))
        assertEquals(Res.string.edit_encrypted, app.notice)
        assertTrue(app.unsaved)
        // Glyphs the subset lacks are emulated, with the text in an invisible layer, so the words are read as the viewer reads them.
        fun shown(doc: PdfDocument) = DocumentText(doc).page(0).text.filterNot { it.isWhitespace() }
        assertTrue(shown(app.viewer.document.doc), "Новыйтекст" in shown(app.viewer.document.doc))

        // Restored, it asks for the password again and comes back with the edit.
        val again = testApp(files, fake, RecentFiles(prefs, { granted.toSet() }), workspaces)
        again.restore(app.workspaceId!!)
        assertTrue(again.screen is Screen.Password)
        again.submitPassword("secret")
        assertTrue("Новыйтекст" in shown(again.viewer.document.doc))
        assertEquals(1, again.ops.size)

        app.save()
        assertEquals("secret-edited.pdf", askedFor)
        app.saveAs("content://test/out.pdf", "secret-edited.pdf")
        assertFalse(app.unsaved)
        val saved = loadPdf(fake.content.getValue("content://test/out.pdf"))
        assertFalse("opens without a password", saved.decrypted)
        assertTrue("Новыйтекст" in shown(saved.doc))
    }

    @Test
    fun anOpenedFileGetsAThumbnailOfPage1AndItsPageCount() {
        val thumbs = Files.createTempDirectory("thumbs").toFile()
        val recent = RecentFiles(prefs, { granted.toSet() }, thumbDir = thumbs)
        val app = testApp(files, FakeFiles(), recent)
        granted.add("content://test/merged-300")
        app.open(Source("content://test/merged-300", "merged-300.pdf"))
        app.closeViewer()
        val entry = app.recentFiles.single()
        assertEquals(301, entry.pages)
        val png = BitmapFactory.decodeFile(app.thumbnail(entry)!!.path)
        assertEquals(AppState.THUMB_WIDTH, png.width)
        assertTrue("cut at a 3:4 tile at most", png.height <= AppState.THUMB_WIDTH * 4 / 3)
        app.removeRecent(entry)
        assertTrue("the thumbnail goes with its entry", thumbs.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun editsLeftWhenTheAppWasSwipedAwayAreOfferedOnTheLauncher() {
        val fake = FakeFiles()
        val workspaces = Workspaces(Files.createTempDirectory("ws").toFile())
        val app = testApp(files, fake, RecentFiles(prefs, { granted.toSet() }), workspaces)
        app.openFixture("latin-standard14")
        val box = analyzeDocument(app.viewer.document.doc)[0].model.textBoxes[0]
        app.edit(Json.parse("""{"type":"replaceText","elementId":"${box.id}","text":"Annual Report 2026"}"""))
        app.release(finishing = true)

        val next = testApp(files, fake, RecentFiles(prefs, { granted.toSet() }), workspaces)
        assertEquals(Screen.Launcher, next.screen)
        val offered = next.recoverable.single()
        assertEquals("latin-standard14.pdf", offered.name)
        assertEquals(1, offered.ops.size)
        next.restore(offered.id)
        assertTrue(next.unsaved)
        assertEquals("Annual Report 2026", analyzeDocument(next.viewer.document.doc)[0].model.textBoxes[0].text)
        // Discarded, it is gone.
        next.closeViewer()
        next.confirmDiscard()
        assertTrue(next.recoverable.isEmpty())

        val clean = testApp(files, fake, RecentFiles(prefs, { granted.toSet() }), workspaces)
        clean.openFixture("labelled")
        clean.release(finishing = true)
        assertTrue("a document without edits is not offered", testApp(files, fake, RecentFiles(prefs, { granted.toSet() }), workspaces).recoverable.isEmpty())
    }
}
