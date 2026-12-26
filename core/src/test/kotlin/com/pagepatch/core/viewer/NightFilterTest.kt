package com.pagepatch.core.viewer

import com.pagepatch.core.Goldens
import com.pagepatch.core.Rect
import com.pagepatch.core.model.FontCache
import com.pagepatch.core.pdf.PdfDocument
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** The M2 night reading gate: image pixels keep their colours, every other pixel is inverted. */
class NightFilterTest {
    private fun doc(name: String) = PdfDocument.load(Goldens.fixture(name).readBytes())

    /** Pixel rectangles (x0, y0, x1, y1, end exclusive) of image-table.pdf's two images at 2 px/pt, per rotation, worked out by hand. */
    private val expected = mapOf(
        0 to listOf(intArrayOf(540, 352, 620, 412), intArrayOf(120, 644, 200, 724)),
        90 to listOf(intArrayOf(1272, 540, 1332, 620), intArrayOf(960, 120, 1040, 200)),
        180 to listOf(intArrayOf(570, 1272, 650, 1332), intArrayOf(990, 960, 1070, 1040)),
        270 to listOf(intArrayOf(352, 570, 412, 650), intArrayOf(644, 990, 724, 1070)),
    )

    @Test
    fun imageTableKeepsItsImagesAndInvertsTheRest() {
        val doc = doc("image-table")
        val areas = imageAreas(doc, 0, FontCache())
        assertEquals(2, areas.size)
        val view = Rect(0.0, 0.0, 595.0, 842.0)
        for ((rotate, rects) in expected) {
            val (w, h) = if (rotate % 180 == 0) 1190 to 1684 else 1684 to 1190
            val original = IntArray(w * h) { (0xff shl 24) or ((it * 2654435761L).toInt() and 0xffffff) }
            val pixels = original.copyOf()
            applyNightFilter(pixels, w, h, areas, pageToPixels(view, rotate.toDouble(), 2.0))
            var kept = 0
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                val inImage = rects.any { x >= it[0] && x < it[2] && y >= it[1] && y < it[3] }
                val want = if (inImage) original[i] else original[i] xor 0x00ffffff
                if (pixels[i] != want) throw AssertionError("rotate $rotate: pixel $x,$y ${if (inImage) "in an image changed" else "outside images not inverted"}")
                if (inImage) kept++
            }
            assertEquals("rotate $rotate", 80 * 60 + 80 * 80, kept)
        }
    }

    @Test
    fun aFullPageScanIsLeftAsItIs() {
        val doc = doc("scanned")
        val png = ImageIO.read(File(Goldens.root, "golden/renders/scanned-p1.png"))
        val (w, h) = png.width to png.height
        val original = png.getRGB(0, 0, w, h, null, 0, w)
        val pixels = original.copyOf()
        val p = doc.page(0)
        val cb = p.cropBox()
        applyNightFilter(pixels, w, h, imageAreas(doc, 0, FontCache()), pageToPixels(Rect(cb[0], cb[1], cb[0] + cb[2], cb[1] + cb[3]), p.rotation(), w / cb[2]))
        assertArrayEquals(original, pixels)
    }
}
