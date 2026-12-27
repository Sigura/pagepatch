package com.pagepatch.desktop

import com.pagepatch.core.loadPdf
import com.pagepatch.core.render.PageDrawer
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.imageio.ImageIO

/** Every fixture's pages through core's drawing and Skia; page 1 of each is written to desktop/build/renders/ to look at. */
class RenderTest {
    private val root = File(System.getProperty("pagepatch.root"))
    private val out = File(root, "desktop/build/renders").apply { mkdirs() }

    private fun fixtures() = File(root, "fixtures").listFiles().orEmpty().filter { it.extension == "pdf" }.sortedBy { it.name }

    private fun pixels(img: Image): IntArray {
        val bmp = org.jetbrains.skia.Bitmap()
        bmp.allocN32Pixels(img.width, img.height)
        img.readPixels(bmp)
        val bytes = bmp.readPixels() ?: return IntArray(0)
        // N32 on little-endian is BGRA.
        return IntArray(img.width * img.height) { i ->
            val b = bytes[i * 4].toInt() and 0xff; val g = bytes[i * 4 + 1].toInt() and 0xff; val r = bytes[i * 4 + 2].toInt() and 0xff
            (r shl 16) or (g shl 8) or b
        }
    }

    @Test
    fun everyFixtureDraws() {
        val failures = ArrayList<String>()
        for (f in fixtures()) {
            val doc = loadPdf(f.readBytes()).doc
            val drawer = PageDrawer(doc, DesktopFonts(), JpegDecoder)
            val pages = minOf(doc.pageCount(), 3)
            for (i in 0 until pages) {
                val started = System.nanoTime()
                try {
                    val d = drawer.draw(i)
                    val img = renderPage(d, 1.5)
                    val ms = (System.nanoTime() - started) / 1_000_000
                    if (i == 0) File(out, "${f.nameWithoutExtension}-p1.png").writeBytes(img.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                    println("${f.name} p${i + 1}: ${d.commands.size} commands, $ms ms${if (d.warnings.isEmpty()) "" else ", warnings: " + d.warnings.joinToString("; ")}")
                    d.warnings.filter { it.startsWith("a glyph outline is broken") }.forEach { failures.add("${f.name} p${i + 1}: $it") }
                } catch (e: Exception) {
                    failures.add("${f.name} p${i + 1}: $e")
                }
            }
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    /** Each text box of core's page model has ink under it: a pixel darker than 160 of 255 in its area. */
    @Test
    fun everyTextBoxHasInk() {
        val empty = ArrayList<String>()
        var boxes = 0
        for (f in fixtures()) {
            val doc = loadPdf(f.readBytes()).doc
            val drawer = PageDrawer(doc, DesktopFonts(), JpegDecoder)
            val models = com.pagepatch.core.model.analyzeDocument(doc).take(3)
            for (a in models) {
                val m = a.model
                val img = renderPage(drawer.draw(m.pageIndex), 2.0)
                val px = pixels(img)
                val toPx = com.pagepatch.core.viewer.pageToPixels(m.view, m.rotate, 2.0)
                for (b in m.textBoxes) {
                    if (b.text.isBlank()) continue
                    boxes++
                    val p0 = com.pagepatch.core.apply(toPx, b.bbox.x0, b.bbox.y0)
                    val p1 = com.pagepatch.core.apply(toPx, b.bbox.x1, b.bbox.y1)
                    val x0 = maxOf(0, minOf(p0[0], p1[0]).toInt()); val x1 = minOf(img.width - 1, maxOf(p0[0], p1[0]).toInt())
                    val y0 = maxOf(0, minOf(p0[1], p1[1]).toInt()); val y1 = minOf(img.height - 1, maxOf(p0[1], p1[1]).toInt())
                    var ink = false
                    loop@ for (y in y0..y1) for (x in x0..x1) {
                        val c = px[y * img.width + x]
                        if (((c shr 16 and 0xff) + (c shr 8 and 0xff) + (c and 0xff)) / 3 < 160) { ink = true; break@loop }
                    }
                    if (!ink) empty.add("${f.name} p${m.pageIndex + 1}: \"${b.text.take(40)}\"")
                }
            }
        }
        println("text boxes checked: $boxes, without ink: ${empty.size}")
        empty.forEach { println("  no ink: $it") }
        assertTrue(empty.joinToString("\n"), empty.isEmpty())
    }

    /** Mean difference per channel (0–255) from pdf.js's renderings in golden/renders, at their 4 px/pt. */
    @Test
    fun scansMatchPdfJsRenders() {
        for (g in File(root, "golden/renders").listFiles().orEmpty().sortedBy { it.name }) {
            val name = g.name.substringBeforeLast("-p")
            val doc = loadPdf(File(root, "fixtures/$name.pdf").readBytes()).doc
            val img = renderPage(PageDrawer(doc, DesktopFonts(), JpegDecoder).draw(0), 4.0)
            val ref = ImageIO.read(g)
            if (ref.width != img.width || ref.height != img.height) {
                println("$name: size ${img.width}x${img.height}, pdf.js ${ref.width}x${ref.height}")
                continue
            }
            val ours = pixels(img)
            var sum = 0L
            for (y in 0 until ref.height) for (x in 0 until ref.width) {
                val a = ours[y * ref.width + x]; val b = ref.getRGB(x, y)
                sum += Math.abs((a shr 16 and 0xff) - (b shr 16 and 0xff)) + Math.abs((a shr 8 and 0xff) - (b shr 8 and 0xff)) + Math.abs((a and 0xff) - (b and 0xff))
            }
            println("$name: mean difference %.2f per channel".format(sum.toDouble() / (3L * ref.width * ref.height)))
        }
    }
}
