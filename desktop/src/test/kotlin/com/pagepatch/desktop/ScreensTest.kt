package com.pagepatch.desktop

import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.pagepatch.AppState
import com.pagepatch.Screen
import com.pagepatch.core.json.Json
import com.pagepatch.core.loadPdf
import com.pagepatch.core.viewer.DocumentText
import com.pagepatch.document.Mode
import com.pagepatch.imageFromArgb
import com.pagepatch.viewer.FindStatus
import com.pagepatch.viewer.Panel
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher

/**
 * The desktop app's screens drawn off screen, as the window shows them, with core's renderer under the viewer.
 * Each screen is written to desktop/build/screens/ to be looked at.
 */
@OptIn(ExperimentalComposeUiApi::class)
class ScreensTest {
    private val root = File(System.getProperty("pagepatch.root") ?: error("pagepatch.root is not set"))
    private val out = File(root, "desktop/build/screens").apply { mkdirs() }

    /**
     * The test thread as the window's event thread: work that the core and render threads hand back waits here and
     * runs between frames. Without it the scene's default (unconfined) context resumed it on those threads, which
     * then changed the app's state while a frame was composing.
     */
    private class FrameDispatcher : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        fun runPending() {
            while (true) (queue.poll() ?: return).run()
        }
    }

    private class Running(val scene: ImageComposeScene, val app: AppState, private val main: FrameDispatcher) {
        private var time = 0L

        fun frame(): org.jetbrains.skia.Image {
            main.runPending()
            return scene.render(time).also { time += 16_000_000L }
        }

        /** Draws frames until [done] holds, waiting for the core and render threads in between. */
        fun until(what: String, done: () -> Boolean) {
            val end = System.currentTimeMillis() + 20_000
            while (!done()) {
                check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
                frame()
                Thread.sleep(20)
            }
            frame()
        }

        val viewer get() = (app.screen as? Screen.Viewer)?.state
    }

    private fun start(dir: File, width: Int = 1100, licences: Boolean = false): Running {
        var app: AppState? = null
        val main = FrameDispatcher()
        val scene = ImageComposeScene(width, 800, Density(1f), coroutineContext = main) {
            val scope = rememberCoroutineScope()
            val a = app ?: desktopApp(scope, dir).also { app = it }
            DesktopTheme {
                DesktopContent(a)
                if (licences) DesktopLicences {}
            }
        }
        scene.render(0)
        return Running(scene, app!!, main)
    }

    private fun save(r: Running, name: String) {
        val png = r.frame().encodeToData(EncodedImageFormat.PNG)!!.bytes
        File(out, "$name.png").writeBytes(png)
    }

    @Test
    fun theViewerShowsPagesPanelsAndFind() {
        val r = start(Files.createTempDirectory("pagepatch-data").toFile())
        r.frame()
        save(r, "1-launcher-empty")
        r.app.open(sourceOf(File(root, "fixtures/latin-standard14.pdf")))
        r.until("the first page") { r.viewer?.bitmaps?.containsKey(0) == true }
        val v = r.viewer!!
        save(r, "2-viewer")

        v.openPanel(Panel.THUMBNAILS)
        r.until("the thumbnails") { v.thumbnails.size >= minOf(2, v.pageCount) }
        save(r, "3-thumbnails")
        v.openPanel(Panel.NONE)

        v.openFind()
        v.updateQuery("fox")
        v.findNext()
        r.until("a match") { v.findStatus != FindStatus.SEARCHING && v.findStatus != FindStatus.IDLE }
        assertEquals(FindStatus.FOUND, v.findStatus)
        save(r, "4-find")
        v.closeFind()

        v.toggleNight()
        r.until("night pages") { v.bitmaps[0]?.night == true }
        save(r, "5-night")

        r.app.closeViewer()
        r.until("the thumbnail of the recent file") { r.app.recentFiles.firstOrNull()?.let { r.app.thumbnail(it) } != null }
        save(r, "6-launcher-recent")
        assertEquals(listOf("latin-standard14.pdf"), r.app.recentFiles.map { it.name })
        assertNotNull(r.app.thumbnail(r.app.recentFiles.first()))
        r.scene.close()
    }

    @Test
    fun aTextBoxIsAddedInEditModeAndSavedToANewFile() {
        val r = start(Files.createTempDirectory("pagepatch-data").toFile(), width = 1280)
        val source = File(root, "fixtures/latin-standard14.pdf")
        val before = source.readBytes()
        r.app.open(sourceOf(source))
        r.until("the first page") { r.viewer?.bitmaps?.containsKey(0) == true }
        assertEquals("latin-standard14.pdf — PagePatch", title(r))
        r.app.setMode(Mode.EDIT)
        r.until("edit mode") { (r.app.screen as? Screen.Viewer)?.mode == Mode.EDIT }
        r.app.edit(
            Json.obj(
                "type" to Json.Str("addTextBox"), "id" to Json.Str("linux-1"), "pageIndex" to Json.Num(0.0),
                "bbox" to Json.obj("x0" to Json.Num(72.0), "y0" to Json.Num(560.0), "x1" to Json.Num(360.0), "y1" to Json.Num(600.0)),
                "text" to Json.Str("Added on Linux"), "fontSize" to Json.Num(20.0), "fontFamily" to Json.Str("Helvetica"),
            ),
        )
        r.until("the edited page") { r.app.unsaved && r.viewer?.bitmaps?.get(0)?.stale == false }
        save(r, "7-edit")
        assertEquals("● latin-standard14.pdf — PagePatch", title(r))

        val target = File(Files.createTempDirectory("pagepatch-out").toFile(), "edited.pdf")
        r.app.saveAs(target.absolutePath, target.name)
        r.until("the save") { !r.app.unsaved && target.length() > 0 }
        val text = DocumentText(loadPdf(target.readBytes()).doc).page(0).text
        assertTrue(text, text.contains("Added on Linux"))
        assertTrue("the source is untouched", source.readBytes().contentEquals(before))
        assertEquals("edited.pdf — PagePatch", title(r))
        r.app.release(finishing = true)
        r.scene.close()
    }

    @Test
    fun mergeAndPagesListsTheFilesPages() {
        val r = start(Files.createTempDirectory("pagepatch-data").toFile(), width = 1280)
        r.app.openMerge(listOf(sourceOf(File(root, "fixtures/latin-standard14.pdf")), sourceOf(File(root, "fixtures/forms.pdf"))), 0)
        r.until("Merge & Pages") { (r.app.screen as? Screen.Merge)?.let { m -> m.files.size == 2 } == true }
        repeat(40) { r.frame(); Thread.sleep(20) }
        save(r, "8-merge")
        assertEquals("Merge & Pages — PagePatch", title(r))
        r.app.release(finishing = true)
        r.scene.close()
    }

    private fun title(r: Running) = windowTitle(r.app, "PagePatch", "Merge & Pages")

    /** The rest of the screenshot set: a form and an XFA form in edit mode, the licences, and a narrow window. */
    @Test
    fun formsLicencesAndANarrowWindow() {
        for ((fixture, name) in listOf("forms" to "9-form-edit", "xfa-picture" to "10-xfa-form")) {
            val r = start(Files.createTempDirectory("pagepatch-data").toFile(), width = 1280)
            r.app.open(sourceOf(File(root, "fixtures/$fixture.pdf")))
            r.until("the first page") { r.viewer?.bitmaps?.containsKey(0) == true }
            r.app.setMode(Mode.EDIT)
            r.until("the form's fields") { (r.app.screen as? Screen.Viewer)?.mode == Mode.EDIT && r.app.fields.isNotEmpty() && r.viewer?.bitmaps?.get(0)?.stale == false }
            repeat(20) { r.frame(); Thread.sleep(20) }
            save(r, name)
            r.app.release(finishing = true)
            r.scene.close()
        }
        val licences = start(Files.createTempDirectory("pagepatch-data").toFile(), licences = true)
        repeat(20) { licences.frame(); Thread.sleep(20) }
        save(licences, "11-licences")
        licences.scene.close()
        val narrow = start(Files.createTempDirectory("pagepatch-data").toFile(), width = 560)
        narrow.app.open(sourceOf(File(root, "fixtures/latin-standard14.pdf")))
        narrow.until("the first page") { narrow.viewer?.bitmaps?.containsKey(0) == true }
        save(narrow, "12-narrow")
        narrow.app.release(finishing = true)
        narrow.scene.close()
    }

    @Test
    fun theWindowsSizeAndPlaceAreKeptAndAPlaceOffEveryScreenIsLeftToTheDesktop() {
        val dir = Files.createTempDirectory("pagepatch-data").toFile()
        assertEquals(null, loadWindowPrefs(dir))
        val p = WindowPrefs(1300, 900, 40, 30, maximized = true)
        saveWindowPrefs(dir, p)
        assertEquals(p, loadWindowPrefs(dir))
        saveWindowPrefs(dir, WindowPrefs(1000, 700, null, null, maximized = false))
        assertEquals(WindowPrefs(1000, 700, null, null, maximized = false), loadWindowPrefs(dir))
        File(dir, "window.json").writeText("{\"width\": \"wide\", \"height\": 700}")
        assertEquals(null, loadWindowPrefs(dir))
        // Cut short, as by a crash.
        File(dir, "window.json").writeText("{\"width\": 1000")
        assertEquals(null, loadWindowPrefs(dir))
        val screens = listOf(intArrayOf(0, 0, 1920, 1080))
        assertEquals(p, placeOnScreens(p, screens))
        assertEquals(p.copy(x = null, y = null), placeOnScreens(p.copy(x = 2500), screens))
        assertEquals(p.copy(x = null, y = null), placeOnScreens(p.copy(y = 1070), screens))
        assertEquals(p.copy(x = 2500), placeOnScreens(p.copy(x = 2500), screens + listOf(intArrayOf(1920, 0, 1920, 1080))))
    }

    @Test
    fun theViewerOpensWhereTheFileWasLeft() {
        val dir = Files.createTempDirectory("pagepatch-data").toFile()
        val path = File(root, "fixtures/merged-300.pdf")
        val r = start(dir)
        r.app.open(sourceOf(path))
        r.until("a viewport") { (r.viewer?.viewportWidth ?: 0.0) > 0 }
        r.viewer!!.goToPage(41)
        r.frame()
        r.app.closeViewer()
        assertEquals(41, RecentStore(dir).find(path.absolutePath)?.lastPage)
        r.app.open(sourceOf(path))
        r.until("the viewer again") { (r.viewer?.viewportWidth ?: 0.0) > 0 }
        assertEquals(41, r.viewer!!.currentPage)
        r.app.release(finishing = true)
        r.scene.close()
    }

    @Test
    fun droppedOrGivenFilesKeepOnlyPdfsAndAcceptFileUris() {
        val forms = File(root, "fixtures/forms.pdf")
        val got = pdfFiles(listOf(forms.toURI().toString(), "/tmp/notes.txt", File(root, "fixtures/latin-standard14.pdf").absolutePath, "/tmp/SCAN.PDF", "file:not a uri"))
        assertEquals(listOf(forms.absoluteFile, File(root, "fixtures/latin-standard14.pdf").absoluteFile, File("/tmp/SCAN.PDF")), got.map { it.absoluteFile })
    }

    @Test
    fun oneDroppedPdfOpensAndSeveralGoToMergeAndPages() {
        val r = start(Files.createTempDirectory("pagepatch-data").toFile())
        r.app.receive(pdfFiles(listOf(File(root, "fixtures/forms.pdf").toURI().toString())).map(::sourceOf))
        r.until("the viewer") { r.viewer != null }
        r.app.closeViewer()
        r.app.receive(pdfFiles(listOf("fixtures/forms.pdf", "fixtures/latin-standard14.pdf").map { File(root, it).absolutePath }).map(::sourceOf))
        r.until("Merge & Pages") { (r.app.screen as? Screen.Merge)?.let { m -> m.files.size == 2 } == true }
        r.app.release(finishing = true)
        r.scene.close()
    }

    @Test
    fun theLicencesListTheBundledFontsAndTheCodeWithTheirTexts() = kotlinx.coroutines.runBlocking {
        val fonts = DesktopFonts(Files.createTempDirectory("pagepatch-fonts").toFile())
        val list = com.pagepatch.launcher.notices(fonts, emptyList())
        val names = list.map { it.name }
        assertTrue(names.toString(), "Arimo" in names && "IBM Plex Sans" in names && "pdf-lib 1.17.1" in names)
        assertEquals(fonts.bundled().map { it.family }.distinct().size + 4, list.size)
        assertTrue(list.first { it.name == "Arimo" }.read().contains("The Arimo Project Authors"))
        assertTrue(list.first { it.name == "pdf-lib 1.17.1" }.read().contains("MIT"))
        assertTrue(com.pagepatch.launcher.resourceText("licence_skia.txt")().contains("Google Inc."))
    }

    @Test
    fun anAddedFontIsKeptAndRanksFirst() {
        val dir = Files.createTempDirectory("pagepatch-fonts").toFile()
        val bytes = File(root, "fonts/lora").listFiles()!!.first { it.extension == "ttf" }.readBytes()
        val added = DesktopFonts(dir).add("My Lora.ttf", bytes)
        assertTrue(added.isNotEmpty())
        val again = DesktopFonts(dir).list()
        assertEquals("local", again.first().source)
        assertEquals(added.first().family, again.first().family)
    }

    @Test
    fun pixelsComeBackAsWritten() {
        val pixels = intArrayOf(0xFF102030.toInt(), 0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFC08040.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt())
        val image = imageFromArgb(pixels, 3, 2)
        val back = IntArray(6)
        image.readPixels(back)
        assertArrayEquals(pixels, back)
        assertTrue(image.width == 3 && image.height == 2)
    }
}
