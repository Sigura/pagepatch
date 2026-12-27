package com.pagepatch.core.fonts

import com.pagepatch.core.Goldens
import com.pagepatch.core.loadPdf
import com.pagepatch.core.model.analyzeDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class SfntCffTest {
    /** An OpenType font of just `CFF `, head and maxp, as the reference's wrapCffAsOpenType builds one. */
    private fun openType(cff: ByteArray, numGlyphs: Int, unitsPerEm: Int): ByteArray {
        val head = ByteBuffer.allocate(54).putInt(0, 0x00010000).putInt(12, 0x5f0f3cf5).putShort(18, unitsPerEm.toShort()).array()
        val maxp = ByteBuffer.allocate(32).putInt(0, 0x00005000).putShort(4, numGlyphs.toShort()).array()
        val tables = listOf("CFF " to cff, "head" to head, "maxp" to maxp)
        fun pad(n: Int) = (n + 3) and 3.inv()
        val dir = 12 + 16 * tables.size
        val out = ByteBuffer.allocate(dir + tables.sumOf { pad(it.second.size) })
        out.put("OTTO".toByteArray(Charsets.ISO_8859_1)).putShort(tables.size.toShort()).putShort(0).putShort(0).putShort(0)
        var at = dir
        for ((tag, data) in tables) {
            out.put(tag.toByteArray(Charsets.ISO_8859_1)).putInt(0).putInt(at).putInt(data.size)
            at += pad(data.size)
        }
        at = dir
        for ((_, data) in tables) { out.put(at, data); at += pad(data.size) }
        return out.array()
    }

    private fun shape(p: List<PathCmd>) = p.joinToString(" ") { c -> c.op + c.p.joinToString(",") }

    @Test fun cffOutlinesInAnOpenTypeFontMatchTheBareProgram() {
        val font = analyzeDocument(loadPdf(Goldens.fixture("type1-cff").readBytes()).doc)[0].boxes[1].runs[0].font
        assertEquals("CFF", font.programKind())
        val cff = font.programBytes()!!
        val bare = loadGlyphProgram("CFF", cff, null)
        val otf = loadGlyphProgram("OpenType", openType(cff, bare.numGlyphs, 1000), null)
        assertTrue(bare.numGlyphs > 1)
        for (g in 1 until bare.numGlyphs) assertEquals("glyph $g", shape(bare.path(g)), shape(otf.path(g)))
        // A 2048-unit em scales the same outlines to 1000/2048.
        val big = loadGlyphProgram("OpenType", openType(cff, bare.numGlyphs, 2048), null)
        val g = (1 until bare.numGlyphs).first { bare.path(it).isNotEmpty() }
        assertEquals(bare.path(g)[0].p[0] * 1000 / 2048, big.path(g)[0].p[0], 1e-9)
    }
}
