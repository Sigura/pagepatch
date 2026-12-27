package com.pagepatch.desktop

import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.pagepatch.imageFromArgb
import com.pagepatch.viewer.Panel
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The desktop app's screens drawn off screen, as the window shows them, with core's renderer under the viewer.
 * Each screen is written to desktop/build/screens/ to be looked at.
 */
@OptIn(ExperimentalComposeUiApi::class)
class ScreensTest {
    private val root = File(System.getProperty("pagepatch.root") ?: error("pagepatch.root is not set"))
    private val out = File(root, "desktop/build/screens").apply { mkdirs() }

    private class Running(val scene: ImageComposeScene, val app: DesktopApp) {
        private var time = 0L

        fun frame() = scene.render(time).also { time += 16_000_000L }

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
    }

    private fun start(store: RecentStore): Running {
        var app: DesktopApp? = null
        val scene = ImageComposeScene(1100, 800, Density(1f)) {
            val scope = rememberCoroutineScope()
            val a = app ?: DesktopApp(scope, store).also { app = it }
            DesktopTheme { DesktopContent(a) }
        }
        scene.render(0)
        return Running(scene, app!!)
    }

    private fun save(r: Running, name: String) {
        val png = r.frame().encodeToData(EncodedImageFormat.PNG)!!.bytes
        File(out, "$name.png").writeBytes(png)
    }

    @Test
    fun theViewerShowsPagesPanelsAndFind() {
        val store = RecentStore(Files.createTempDirectory("pagepatch-recent").toFile())
        val r = start(store)
        r.frame()
        save(r, "1-launcher-empty")
        r.app.open(File(root, "fixtures/latin-standard14.pdf"))
        r.until("the first page") { (r.app.screen as? Screen.Viewer)?.state?.bitmaps?.containsKey(0) == true }
        val v = (r.app.screen as Screen.Viewer).state
        save(r, "2-viewer")

        v.openPanel(Panel.THUMBNAILS)
        r.until("the thumbnails") { v.thumbnails.size >= minOf(2, v.pageCount) }
        save(r, "3-thumbnails")
        v.openPanel(Panel.NONE)

        v.openFind()
        v.updateQuery("fox")
        v.findNext()
        r.until("a match") { v.findStatus != com.pagepatch.viewer.FindStatus.SEARCHING && v.findStatus != com.pagepatch.viewer.FindStatus.IDLE }
        assertEquals(com.pagepatch.viewer.FindStatus.FOUND, v.findStatus)
        save(r, "4-find")
        v.closeFind()

        v.toggleNight()
        r.until("night pages") { v.bitmaps[0]?.night == true }
        save(r, "5-night")

        r.app.closeViewer()
        r.until("the thumbnail of the recent file") { r.app.recent.firstOrNull()?.let { r.app.thumbnailOf(it) } != null }
        save(r, "6-launcher-recent")
        assertEquals(listOf("latin-standard14.pdf"), r.app.recent.map { it.name })
        assertNotNull(r.app.thumbnailOf(r.app.recent.first()))
        r.scene.close()
    }

    @Test
    fun theViewerOpensWhereTheFileWasLeft() {
        val store = RecentStore(Files.createTempDirectory("pagepatch-recent").toFile())
        val path = File(root, "fixtures/merged-300.pdf")
        val r = start(store)
        r.app.open(path)
        r.until("the viewer") { r.app.screen is Screen.Viewer }
        val v = (r.app.screen as Screen.Viewer).state
        r.until("a viewport") { v.viewportWidth > 0 }
        v.goToPage(41)
        r.frame()
        r.app.closeViewer()
        assertEquals(41, store.find(path.absolutePath)?.lastPage)
        r.app.open(path)
        r.until("the viewer again") { (r.app.screen as? Screen.Viewer)?.state?.viewportWidth?.let { it > 0 } == true }
        assertEquals(41, (r.app.screen as Screen.Viewer).state.currentPage)
        r.scene.close()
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
